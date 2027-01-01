package dev.w801.flasher.net

import android.os.SystemClock

/**
 * WWB (W80x Wireless Bridge) v1 — протокол беспроводной прошивки и отладки
 * W80x поверх байтового канала (TCP или BLE GATT).
 *
 * Полная спецификация — docs/wwb-protocol.md. Кратко:
 *
 *  - Канал до HELLO прозрачен: байты консоли платы идут как есть (монитор).
 *  - Кадр: [A5 5A][cmd:1][len:2 LE][payload:len][crc16:2 BE],
 *    CRC16-CCITT/FALSE (poly 0x1021, init 0xFFFF) по байтам cmd+len+payload.
 *  - Команды (телефон → плата): HELLO, CONSOLE, WRITE (последовательная
 *    запись в OTA-окно), END (проверка образа), REBOOT.
 *  - Ответы (плата → телефон): ACK (echo команды), NAK, CONSOLE.
 *
 * Запись идёт в OTA-окно прошивки моста (wm_ota_ops: begin → write* → end),
 * REBOOT применяет образ силами secboot — как штатный OTA WM IoT SDK.
 * Поэтому беспроводная прошивка работает только с образами приложений (.img)
 * и требует на плате OTA-совместимую таблицу разделов.
 */
object Wwb {

    /** Магия кадра. */
    const val MAGIC_0 = 0xA5
    const val MAGIC_1 = 0x5A

    /** Версия протокола. */
    const val VERSION = 1

    // ---- команды (телефон → плата) ----
    const val CMD_HELLO = 0x01
    const val CMD_CONSOLE = 0x02
    const val CMD_WRITE = 0x03
    const val CMD_END = 0x04
    const val CMD_REBOOT = 0x05

    // ---- зарезервировано для v2 (плата отвечает NAK «не поддерживается») ----
    const val CMD_ERASE = 0x06
    const val CMD_READ = 0x07

    // ---- ответы (плата → телефон) ----
    const val RSP_CONSOLE = 0x02
    const val RSP_ACK = 0x8F
    const val RSP_NAK = 0x8E

    /** Коды ошибок NAK. */
    const val ERR_ARGS = 0x01
    const val ERR_FLASH = 0x02
    const val ERR_TOO_LARGE = 0x03
    const val ERR_UNSUPPORTED = 0x04
    const val ERR_STATE = 0x05

    /** Байты кадра без payload. */
    const val OVERHEAD = 6

    /** Максимальный payload кадра (WRITE ≤ 1024 по TCP; BLE меньше — см. транспорт). */
    const val MAX_PAYLOAD = 1024

    /** Ответ HELLO: [echo:1][proto:1][ota_size:4][max_write:2] — всего 8 байт. */
    const val HELLO_ACK_PAYLOAD = 8

    data class Frame(val cmd: Int, val payload: ByteArray)

    /**
     * CRC16-CCITT/FALSE (полином 0x1021, init 0xFFFF, без отражений) —
     * как в протоколе дампа WDMP (firmware/read_flash_test).
     */
    fun crc16(data: ByteArray, from: Int = 0, length: Int = data.size): Int {
        var crc = 0xFFFF
        val end = from + length
        for (i in from until end) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc
    }

    /** CRC16 по байтам заголовка (cmd, lenLE) и затем по payload. */
    private fun crc16Parts(cmd: Int, lo: Int, hi: Int, payload: ByteArray): Int {
        var crc = 0xFFFF
        for (b in intArrayOf(cmd, lo, hi)) {
            crc = crc xor ((b and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF
                else (crc shl 1) and 0xFFFF
            }
        }
        for (byte_ in payload) {
            crc = crc xor ((byte_.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF
                else (crc shl 1) and 0xFFFF
            }
        }
        return crc
    }

    /** Собрать кадр с полезной нагрузкой [payload]. */
    fun buildFrame(cmd: Int, payload: ByteArray): ByteArray {
        val len = payload.size
        require(len <= MAX_PAYLOAD) { "WWB: payload больше $MAX_PAYLOAD байт" }
        val out = ByteArray(OVERHEAD + len)
        out[0] = MAGIC_0.toByte()
        out[1] = MAGIC_1.toByte()
        out[2] = cmd.toByte()
        out[3] = (len and 0xFF).toByte()
        out[4] = ((len shr 8) and 0xFF).toByte()
        if (len > 0) System.arraycopy(payload, 0, out, 5, len)
        val crc = crc16Parts(cmd, len and 0xFF, (len shr 8) and 0xFF, payload)
        out[5 + len] = ((crc shr 8) and 0xFF).toByte()
        out[5 + len + 1] = (crc and 0xFF).toByte()
        return out
    }

    /**
     * Прочитать один кадр из [reader]. null — таймаут.
     * Мусор до магии пропускается; кадр с неверным CRC отбрасывается,
     * поиск магии продолжается.
     */
    fun readFrame(reader: ChunkReader, timeoutMs: Long): Frame? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (now >= deadline) return null

            // магия
            var b = reader.readByte(deadline - SystemClock.elapsedRealtime())
            if (b < 0) return null
            if (b != MAGIC_0) continue
            b = reader.readByte(100)
            if (b < 0) return null
            if (b != MAGIC_1) continue

            // заголовок
            val cmd = reader.readByte(200)
            val lo = reader.readByte(200)
            val hi = reader.readByte(200)
            if (cmd < 0 || lo < 0 || hi < 0) return null
            val len = (lo and 0xFF) or ((hi and 0xFF) shl 8)
            if (len > MAX_PAYLOAD) continue

            // payload
            val payload = ByteArray(len)
            var got = 0
            while (got < len) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) return null
                val piece = reader.readByte(minOf(left, 500))
                if (piece < 0) return null
                payload[got++] = piece.toByte()
            }

            // crc
            val c0 = reader.readByte(200)
            val c1 = reader.readByte(200)
            if (c0 < 0 || c1 < 0) return null
            val wire = ((c0 and 0xFF) shl 8) or (c1 and 0xFF)
            if (crc16Parts(cmd, lo, hi, payload) != wire) continue

            return Frame(cmd, payload)
        }
    }

    /** Байты в HEX для лога. */
    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it) }
}
