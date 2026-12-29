package dev.w801.flasher.serial

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.os.Build
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Байтовый источник для движков приёма. Реализации: синхронный PortReader
 * (одиночные bulk-read) и асинхронный AsyncSerialReader (очередь запросов
 * UsbRequest к IN-endpoint). DumpEngine работает с любой из них одинаково.
 */
interface ByteSource {
    /**
     * Прочитать один байт.
     * @param timeoutMs сколько ждать данных.
     * @return 0..255 или -1, если за таймаут ничего не пришло.
     */
    fun readByte(timeoutMs: Int): Int

    /** Освободить ресурсы читателя; вызывается движком по окончании приёма. */
    fun close() {}
}

/**
 * Асинхронный читатель bulk-IN endpoint'а USB-UART моста — путь приёма дампа.
 *
 * Синхронный port.read() — это одиночный bulkTransfer: между вызовами
 * (открытие SAF-файла, логирование, пауза сборщика мусора) у моста нет
 * запроса на чтение, и накопленное в его маленьком буфере (порядка 32 байт)
 * теряется. Разреженный XMODEM это переживает, а непрерывный поток
 * DATA-кадров WDMP (4120 байт подряд) приходил только обрывками-хвостами
 * (см. CHANGELOG и README прошивки read_flash_test).
 *
 * Здесь REQUEST_COUNT запросов UsbRequest (ByteBuffer каждый) постоянно стоят
 * в очереди к IN-endpoint'у: пакеты моста принимает само ядро в буферы
 * запросов, поэтому паузы приложения больше не теряют байты. Завершённые
 * порции складываются в очередь чанков для потребителя; readByte совместим
 * с PortReader.
 *
 * Использует public-UsbRequest-API Android 13 (initialize(connection,
 * endpoint) + queue(ByteBuffer)), поэтому класс помечен @RequiresApi и
 * создаваться должен только после проверки SDK_INT (см.
 * SerialConnection.openAsyncReader): на более старых Android вызывающий код
 * получает null и откатывается на синхронный PortReader.
 *
 * Пока читатель открыт, никто другой не должен читать порт (монитор
 * приостановлен, синхронные read() не вызываются); запись в OUT-endpoint
 * конфликтом не является.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class AsyncSerialReader(
    private val connection: UsbDeviceConnection,
    private val endpoint: UsbEndpoint,
    private val onChunk: ((ByteArray, Int) -> Unit)? = null
) : ByteSource {

    companion object {
        /** Запросов в очереди ядра: пока один перезаправляется, остальные продолжают принимать. */
        private const val REQUEST_COUNT = 4

        private const val REQUEST_SIZE = 4096

        /** Готовые чанки для потребителя: ~128 КБ ≈ секунда потока на 115200 бод. */
        private const val CHUNK_QUEUE_CAP = 32
    }

    private val requests = Array(REQUEST_COUNT) { UsbRequest() }
    private val buffers = Array(REQUEST_COUNT) { ByteBuffer.allocate(REQUEST_SIZE) }
    private val chunks = LinkedBlockingQueue<ByteArray>(CHUNK_QUEUE_CAP)

    private var worker: Thread? = null

    @Volatile
    private var running = false

    // Текущий недоеденный чанк — аналог буфера PortReader.
    private var current: ByteArray? = null
    private var pos = 0

    /**
     * Поставить запросы в очередь ядра и запустить поток-обработчик.
     * @return false — Android до 13 либо ядро не приняло запросы; вызывающий
     *         код должен закрыть читатель и откатиться на синхронный PortReader.
     */
    fun start(): Boolean {
        if (running) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        running = true
        try {
            for (i in requests.indices) {
                val request = requests[i]
                val buffer = buffers[i]
                request.setClientData(buffer)
                if (!request.initialize(connection, endpoint)) return failStart()
                buffer.clear()
                if (!request.queue(buffer)) return failStart()
            }
        } catch (_: Exception) {
            return failStart()
        }
        worker = Thread({ runWorker() }, "w80x-usb-async-reader").also { it.start() }
        return true
    }

    private fun failStart(): Boolean {
        running = false
        for (r in requests) {
            try {
                r.cancel()
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun runWorker() {
        // Выходим, когда все REQUEST_COUNT запросов «вышли из строя»: close()
        // снимает running и отменяет каждый запрос — отменённые завершаются,
        // requestWait() их возвращает, и счётчик доходит до REQUEST_COUNT.
        var retired = 0
        while (retired < REQUEST_COUNT) {
            val request = try {
                connection.requestWait()
            } catch (_: Exception) {
                break
            } ?: break
            val buffer = request.clientData as? ByteBuffer
            if (buffer == null) {
                retired++
                continue
            }
            val received = buffer.position()
            if (running && received > 0) {
                val data = ByteArray(received)
                try {
                    buffer.rewind()
                    buffer.get(data)
                } catch (_: Exception) {
                    data.fill(0)
                }
                deliver(data)
            }
            buffer.clear()
            if (running) {
                if (!request.queue(buffer)) {
                    running = false
                    retired++
                }
            } else {
                retired++
            }
        }
    }

    /** Отдать порцию потребителю; при переполнении очереди — дождаться его. */
    private fun deliver(data: ByteArray) {
        onChunk?.let {
            try {
                it(data, data.size)
            } catch (_: Exception) {
            }
        }
        while (!chunks.offer(data)) {
            if (!running) return
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /**
     * Прочитать один байт.
     * @param timeoutMs сколько ждать данных.
     * @return 0..255 или -1, если за таймаут ничего не пришло.
     */
    override fun readByte(timeoutMs: Int): Int {
        var chunk = current
        if (chunk == null || pos >= chunk.size) {
            chunk = try {
                chunks.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } ?: return -1
            current = chunk
            pos = 0
        }
        return chunk[pos++].toInt() and 0xFF
    }

    override fun close() {
        running = false
        // Отменяем даже запросы, стоящие в ядре: отменённые завершаются
        // пустыми, requestWait() возвращается и поток корректно выходит.
        for (r in requests) {
            try {
                r.cancel()
            } catch (_: Exception) {
            }
        }
        worker?.let { t ->
            try {
                t.join(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        for (r in requests) {
            try {
                r.close()
            } catch (_: Exception) {
            }
        }
        chunks.clear()
    }
}
