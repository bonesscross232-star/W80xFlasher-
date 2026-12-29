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
 */
class PortReader(
    private val port: UsbSerialPort,
    private val onRead: ((ByteArray, Int) -> Unit)? = null,
    private val threaded: Boolean = false
) : ByteSource {

    private companion object {
        /** Готовые чанки для потребителя: 64 × 4096 = 256 КБ ≈ 22 с потока на 115200 бод. */
        private const val CHUNK_QUEUE_CAP = 64

        /** Таймаут одиночного port.read() в потоке: короткий, чтобы close() не ждал долго. */
        private const val READ_TIMEOUT_MS = 50
    }

    private val buf = ByteArray(4096)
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
            worker = thread(name = "w80x-port-reader") { readLoop() }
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
                // Переполнение очереди: ждём потребителя; при close() выходим.
                while (!chunks.offer(chunk)) {
                    if (!running) return
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
        }
    }

    /**
     * Прочитать один байт.
     * @param timeoutMs сколько ждать данных.
     * @return 0..255 или -1, если за таймаут ничего не пришло.
     */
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

    /** Сбросить накопленный буфер (аналог empty_read() из flash.py). */
    fun drain() {
        pos = 0
        len = 0
        if (threaded) {
            current = null
            currentPos = 0
            chunks.clear()
        }
    }

    /** Остановить поток чтения и отбросить буферы (действует в режиме [threaded]). */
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
