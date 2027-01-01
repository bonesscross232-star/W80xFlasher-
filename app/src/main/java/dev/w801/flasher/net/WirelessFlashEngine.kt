package dev.w801.flasher.net

import android.os.SystemClock
import dev.w801.flasher.serial.FlashEngine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.InputStream

/**
 * Движок беспроводной прошивки по протоколу WWB: работает поверх любого
 * [WirelessTransport] (Wi-Fi TCP или BLE) так же, как FlashEngine поверх
 * SerialConnection.
 *
 * Сценарий (как у examples/ota/ota_ops из wm_iot_sdk):
 *
 *   HELLO (проверка моста, размер OTA-окна) → WRITE* (последовательная
 *   запись образа в OTA-окно, блоками ≤ maxWrite) → END (проверка образа
 *   платой: заголовок + CRC) → REBOOT (secboot применяет образ).
 *
 * Фазы и прогресс — те же [FlashEngine.FlashProgress], поэтому UI
 * (MainActivity) отображает их без изменений.
 */
class WirelessFlashEngine(
    private val transport: WirelessTransport,
    private val log: (String) -> Unit,
    private val onProgress: (FlashEngine.FlashProgress) -> Unit,
    private val onConsole: (String) -> Unit = {}
) {

    class WwbException(message: String) : Exception(message)

    /** Ответ на HELLO: параметры моста. */
    data class HelloInfo(
        val protoVersion: Int,
        /** Размер OTA-окна в байтах (максимальный принимаемый образ). */
        val otaSize: Long,
        /** Максимум байт в одном WRITE, который принимает плата. */
        val maxWrite: Int
    )

    companion object {
        private const val HELLO_TIMEOUT_MS = 6000L
        private const val ACK_TIMEOUT_MS = 8000L
        private const val END_ACK_TIMEOUT_MS = 30000L
        private const val REBOOT_ACK_TIMEOUT_MS = 5000L
        private const val PROGRESS_EMIT_MS = 250L
        private const val MIN_WRITE_BLOCK = 64
    }

    private val reader = ChunkReader()

    // ------------------------------------------------------------------ владение каналом

    /** Перехватить входящие байты у монитора на время сессии WWB. */
    private fun begin() {
        transport.setByteSink(reader::push)
        reader.drain()
    }

    /** Вернуть байты монитору. */
    private fun finish() {
        transport.setByteSink(null)
    }

    // ------------------------------------------------------------------ обмен кадрами

    private fun sendFrame(cmd: Int, payload: ByteArray = ByteArray(0)) {
        if (!transport.isConnected()) throw WwbException("Соединение потеряно")
        try {
            transport.write(Wwb.buildFrame(cmd, payload), 5000)
        } catch (e: IOException) {
            throw WwbException("Не удалось отправить кадр WWB: ${e.message}")
        }
    }

    /**
     * Отправить команду и дождаться её ACK. CONSOLE-кадры по пути уходит в
     * [onConsole] и не прерывают ожидание; NAK — ошибка сессии.
     */
    private suspend fun exchange(cmd: Int, payload: ByteArray, timeoutMs: Long, label: String): Wwb.Frame {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        sendFrame(cmd, payload)
        while (true) {
            currentCoroutineContext().ensureActive()
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) throw WwbException("Плата не ответила на $label за ${timeoutMs / 1000} с")
            val frame = Wwb.readFrame(reader, minOf(left, 1000L)) ?: continue
            when (frame.cmd) {
                Wwb.RSP_CONSOLE -> {
                    onConsole(String(frame.payload, Charsets.UTF_8))
                    continue
                }
                Wwb.RSP_NAK -> {
                    val failedCmd = if (frame.payload.isNotEmpty()) "0x%02X".format(frame.payload[0].toInt() and 0xFF) else "?"
                    val code = if (frame.payload.size > 1) frame.payload[1].toInt() and 0xFF else -1
                    val reason = when (code) {
                        Wwb.ERR_ARGS -> "неверные аргументы"
                        Wwb.ERR_FLASH -> "ошибка записи во Flash"
                        Wwb.ERR_TOO_LARGE -> "блок больше допустимого"
                        Wwb.ERR_UNSUPPORTED -> "команда не поддерживается"
                        Wwb.ERR_STATE -> "недопустимое состояние сессии"
                        else -> "код $code"
                    }
                    throw WwbException("Плата отклонила $label (NAK, команда $failedCmd: $reason)")
                }
                Wwb.RSP_ACK -> {
                    if (frame.payload.isEmpty() || (frame.payload[0].toInt() and 0xFF) != cmd) continue
                    return frame
                }
                else -> continue
            }
        }
    }

    // ------------------------------------------------------------------ публичные сценарии

    /** Рукопожатие: проверка моста, версии протокола и OTA-окна. */
    suspend fun hello(): HelloInfo {
        val ack = exchange(
            Wwb.CMD_HELLO,
            byteArrayOf(Wwb.VERSION.toByte()),
            HELLO_TIMEOUT_MS,
            "HELLO"
        )
        if (ack.payload.size < Wwb.HELLO_ACK_PAYLOAD) {
            throw WwbException("Некорректный ответ HELLO (${ack.payload.size} байт)")
        }
        fun u16(o: Int) =
            (ack.payload[o].toInt() and 0xFF) or ((ack.payload[o + 1].toInt() and 0xFF) shl 8)

        fun u32(o: Int): Long {
            var v = 0L
            for (k in 0..3) v = v or ((ack.payload[o + k].toLong() and 0xFF) shl (8 * k))
            return v
        }
        // payload: [echo:1][proto:1][ota_size:4 LE][max_write:2 LE]
        val proto = ack.payload[1].toInt() and 0xFF
        val otaSize = u32(2)
        val maxWrite = u16(6)
        if (proto != Wwb.VERSION) {
            throw WwbException("Плата говорит на WWB v$proto, приложение — v${Wwb.VERSION}")
        }
        return HelloInfo(proto, otaSize, maxWrite)
    }

    /**
     * Тест беспроводной связи: HELLO без записи.
     * @return строка-описание моста для лога.
     */
    suspend fun testConnection(): String {
        begin()
        try {
            onProgress(FlashEngine.FlashProgress(FlashEngine.Phase.SYNC, "Связь с беспроводным мостом…"))
            val info = hello()
            onProgress(FlashEngine.FlashProgress(FlashEngine.Phase.DONE, "Мост на связи"))
            return "WWB v${info.protoVersion}, OTA-окно ${info.otaSize} байт, блок WRITE ${info.maxWrite} байт"
        } finally {
            finish()
        }
    }

    /**
     * Беспроводная прошивка образа приложения (.img, с 64-байтовым заголовком):
     * HELLO → WRITE* (последовательная запись в OTA-окно) → END → REBOOT.
     *
     * @param openStream открывает поток файла образа (может вызываться повторно).
     * @param size размер файла.
     */
    suspend fun flashFile(openStream: () -> InputStream, size: Long) {
        begin()
        try {
            onProgress(FlashEngine.FlashProgress(FlashEngine.Phase.SYNC, "Связь с беспроводным мостом…"))
            log("WWB: рукопожатие")
            val info = hello()
            log("Мост: WWB v${info.protoVersion}, OTA-окно ${info.otaSize}, блок ${info.maxWrite} байт")
            if (info.otaSize in 1 until size) {
                throw WwbException(
                    "Образ (${size} байт) больше OTA-окна платы (${info.otaSize} байт). " +
                        "Пересоберите плату с таблицей разделов WITH_OTA (см. docs/wwb-protocol.md)"
                )
            }
            if (size < 64 + 16) {
                throw WwbException("Файл слишком мал для образа W80x (нет 64-байтового заголовка)")
            }

            val block = info.maxWrite
                .coerceAtMost(transport.maxWritePayload)
                .coerceAtLeast(MIN_WRITE_BLOCK)

            val stream = try {
                openStream()
            } catch (e: Exception) {
                throw WwbException("Не удалось открыть файл: ${e.message}")
            }

            onProgress(FlashEngine.FlashProgress(FlashEngine.Phase.TRANSFER, "Передача образа (WWB)…"))
            log("Передача: $size байт блоками по $block байт")
            val start = SystemClock.elapsedRealtime()
            var lastEmit = 0L
            var done = 0L
            stream.use { input ->
                val buf = ByteArray(block)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = readFully(input, buf, block)
                    if (n == 0) break
                    val piece = if (n == block) buf else buf.copyOf(n)
                    exchange(Wwb.CMD_WRITE, piece, ACK_TIMEOUT_MS, "WRITE @ $done")
                    done += n
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastEmit >= PROGRESS_EMIT_MS || done >= size) {
                        lastEmit = now
                        val speed = if (now > start && done > 0) done * 1000 / (now - start) else 0
                        onProgress(
                            FlashEngine.FlashProgress(
                                FlashEngine.Phase.TRANSFER, "Передача образа…",
                                done, size, speed
                            )
                        )
                    }
                }
            }
            if (done != size) {
                throw WwbException("Передано $done байт из $size — файл изменился во время чтения?")
            }

            onProgress(FlashEngine.FlashProgress(FlashEngine.Phase.REBOOT, "Проверка образа платой…"))
            log("WWB: END — плата проверяет образ (заголовок, CRC)")
            exchange(Wwb.CMD_END, ByteArray(0), END_ACK_TIMEOUT_MS, "END")

            onProgress(FlashEngine.FlashProgress(FlashEngine.Phase.REBOOT, "Перезагрузка платы…"))
            log("WWB: REBOOT — secboot применит образ и перезагрузит плату")
            try {
                exchange(Wwb.CMD_REBOOT, ByteArray(0), REBOOT_ACK_TIMEOUT_MS, "REBOOT")
            } catch (_: WwbException) {
                // плата могла перезагрузиться, не успев ответить — не страшно
                log("Плата перезагрузилась без подтверждения REBOOT (допустимо)")
            }
            delay(500)

            onProgress(FlashEngine.FlashProgress(FlashEngine.Phase.DONE, "Прошивка завершена"))
            log("Готово! OTA-образ передан; после перезагрузки плата запустит новую прошивку.")
        } finally {
            finish()
        }
    }

    // ------------------------------------------------------------------ чтение потока

    /** Заполнить [want] байт буфера; @return сколько прочитано (0 — конец потока). */
    private fun readFully(input: InputStream, buf: ByteArray, want: Int): Int {
        var got = 0
        while (got < want) {
            val n = input.read(buf, got, want - got)
            if (n < 0) return got
            got += n
        }
        return got
    }
}
