package dev.w801.flasher.serial

import com.hoho.android.usbserial.driver.UsbSerialPort
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Посимвольное чтение из USB-порта с внутренним буфером:
 * данные, пришедшие сверх одного запрошенного байта, не теряются —
 * это важно для XMODEM (за ответом могут следовать 'C' и пр.).
 *
 * Используется движком прошивки, пока фоновый поток чтения монитора
 * приостановлен; для приёма дампа — запасной синхронный источник,
 * когда недоступен асинхронный AsyncSerialReader (Android до 13 или
 * мост без bulk-IN endpoint'а).
 *
 * Два режима:
 *  - по умолчанию (XMODEM, разрежённый трафик) readByte() сам вызывает
 *    port.read() по мере надобности;
 *  - в режиме [threaded] (запасной путь дампа) выделенный поток
 *    непрерывно читает порт и складывает готовые чанки в очередь для
 *    движка — как AsyncSerialReader складывает завершённые UsbRequest.
 *    Между вызовами port.read() в однопоточном режиме движок успевает
 *    обработать кадр (CRC, запись в SAF-файл, логирование, GC), и на это
 *    время у моста CH34x нет запроса на чтение: его маленький буфер
 *    (~32 байта) переполняется и непрерывный поток DATA-кадров WDMP
 *    приходит обрывками. Поток чтения держит запрос почти постоянно,
 *    паузы потребителя (запись в файл, логирование) уходят в очередь.
 *
 * Параметры threaded-режима подобраны под CH34x на Android 12:
 * короткий таймаут read (10 мс) уменьшает окна без IN-запроса;
 * очередь 128×8 КиБ держит ~1 с потока на 115200 бод, чтобы
 * обработка кадра (CRC, запись в SAF) не останавливала чтение;
 * приоритет потока выше обычного, чтобы GC/UI реже вытесняли reader.
 */
class PortReader(
    private val port: UsbSerialPort,
    private val onRead: ((ByteArray, Int) -> Unit)? = null,
    private val threaded: Boolean = false
) : ByteSource {

    private companion object {
        /**
         * Готовые чанки для потребителя.
         * 128 × 8192 ≈ 1 МиБ ≈ 90 с потока на 115200 бод — с запасом
         * на паузы записи SAF и логирования при блоках WDMP до 4096 байт.
         */
        private const val CHUNK_QUEUE_CAP = 128

        /**
         * Таймаут одиночного port.read() в потоке.
         * 50 мс было слишком много: буфер CH34x (~32–64 байта) на 115200 бод
         * заполняется за ~3–5 мс; длинный простой без IN-запроса ронял
         * DATA-кадры WDMP (в логах — 657 из 4120 байт после ACK по BEGIN).
         * 10 мс держит запрос чаще, close() всё ещё завершается за разумное время.
         */
        private const val READ_TIMEOUT_MS = 10

        /** Размер одного bulk-read; кратен типичному max-packet CH34x (32). */
        private const val READ_BUFFER_SIZE = 8192
    }

    private val buf = ByteArray(if (threaded) READ_BUFFER_SIZE else 4096)
    private var pos = 0
    private var len = 0

    // ---- режим непрерывного чтения ----
    private val chunks = LinkedBlockingQueue<ByteArray>(CHUNK_QUEUE_CAP)
    private var worker: Thread? = null

    @Volatile
    private var running = false

    // Текущий недоеденный чанк — аналог буфера одиночного режима.
    private var current: ByteArray? = null
    private var currentPos = 0

    init {
        if (threaded) {
            running = true
            worker = thread(name = "w80x-port-reader", priority = Thread.NORM_PRIORITY + 2) {
                readLoop()
            }
        }
    }

    private fun readLoop() {
        while (running) {
            val n = try {
                port.read(buf, READ_TIMEOUT_MS)
            } catch (_: Exception) {
                running = false
                break
            }
            if (n > 0) {
                val chunk = buf.copyOf(n)
                onRead?.invoke(chunk, n)
                var offered = chunks.offer(chunk)
                while (!offered) {
                    if (!running) return
                    try {
                        Thread.sleep(2)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                    offered = try {
                        chunks.offer(chunk, 20, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
        }
    }

    /** Read one available chunk; the returned array is owned by the caller. */
    fun readChunk(timeoutMs: Int): ByteArray? {
        if (threaded) {
            var chunk = current
            if (chunk == null || currentPos >= chunk.size) {
                chunk = try {
                    chunks.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    null
                } ?: return null
                current = chunk
                currentPos = 0
            }
            val result = chunk.copyOfRange(currentPos, chunk.size)
            current = null
            currentPos = 0
            return result
        }
        pos = 0
        len = port.read(buf, timeoutMs)
        if (len <= 0) return null
        val chunk = buf.copyOf(len)
        onRead?.invoke(chunk, len)
        pos = 0
        len = 0
        return chunk
    }
    override fun readByte(timeoutMs: Int): Int {
        if (threaded) {
            var chunk = current
            if (chunk == null || currentPos >= chunk.size) {
                chunk = try {
                    chunks.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    null
                } ?: return -1
                current = chunk
                currentPos = 0
            }
            return chunk[currentPos++].toInt() and 0xFF
        }
        if (pos >= len) {
            pos = 0
            len = port.read(buf, timeoutMs)
            if (len <= 0) return -1
            onRead?.invoke(buf.copyOf(len), len)
        }
        return buf[pos++].toInt() and 0xFF
    }

    fun queuedBytes(): Int {
        if (!threaded) return 0
        var sum = 0
        for (c in chunks) {
            sum += c.size
        }
        val cur = current
        if (cur != null && currentPos < cur.size) {
            sum += cur.size - currentPos
        }
        return sum
    }

    fun drain() {
        pos = 0
        len = 0
        if (threaded) {
            current = null
            currentPos = 0
            chunks.clear()
        }
    }

    override fun close() {
        if (!threaded) return
        running = false
        worker?.let {
            try {
                it.join(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        chunks.clear()
    }
}
