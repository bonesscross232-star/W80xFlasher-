package dev.w801.flasher.serial

/**
 * Протокол прошивки чипов WinnerMicro W800-семейства (W801, W806; ядро XT804) —
 * побайтно по официальному tools/wm/flash.py из WM IoT SDK (wm_iot_sdk).
 * Кадр стирания 1 МБ (W806/Air103) — из проверенного открытого флешера
 * w80xflash (github.com/kicer/w80xflash), для 2 МБ — сам flash.py.
 *
 * Последовательность (как в flash.py):
 *  1. Порт 115200 8N1, RTS/DTR деактивированы.
 *  2. Сброс платы: RTS=1 (сброс) -> RTS=0 (запуск), ~10 мс.
 *  3. Синхронизация: слать 0x1B каждые ~10 мс, ждать 5 подряд 'C' (0x43)
 *     (загрузчик ROM при этом печатает баннер, например "Secboot V0.6").
 *  4. (Опционально) смена скорости: команда из BAUD_CMDS, 20 мс, переключение порта.
 *  5. Стирание флеша: команда стирания для объёма флеша платы
 *     (ERASE_CMD_2M / ERASE_CMD_1M), ждать 5 подряд 'C' (любой другой байт = ошибка).
 *  6. Передача файла по XMODEM-1K (блоки 1024 байта, CRC16, паддинг 0x1A).
 *  7. Команда перезагрузки REBOOT_CMD + импульс RTS — плата стартует с новой прошивкой.
 */
object W80xProtocol {

    // Управляющие символы XMODEM и синхронизации
    const val SOH = 0x01
    const val STX = 0x02
    const val EOT = 0x04
    const val ACK = 0x06
    const val NAK = 0x15
    const val CAN = 0x18
    const val CHAR_C = 0x43   // 'C' — приглашение XMODEM в режиме CRC
    const val ESC = 0x1B      // запрос синхронизации с ROM-загрузчиком

    /** Базовая скорость, на которой ROM-загрузчик ждёт синхронизацию. */
    const val BASE_BAUD = 115200

    /** Сколько подряд 'C' ждём (sync_threshold в flash.py). */
    const val SYNC_THRESHOLD = 5

    /** Скорости, поддерживаемые ROM-загрузчиком (кадры смены скорости есть только на них). */
    val FLASH_BAUDS = intArrayOf(115200, 460800, 921600, 1000000, 2000000)

    // ---- Кадры команд ROM-загрузчика ----
    // Формат: [0x21][длина данных, 2 байта LE][данные] ; внутри данных первые
    // 2 байта — служебная контрольная сумма протокола ROM (алгоритм в документации
    // отсутствует, значения взяты побайтно из проверенных инструментов), затем код
    // команды и параметры.

    /** Команда полного стирания флеша 2 МБ (W800/W801 — flash.py, wm_iot_sdk). */
    val ERASE_CMD_2M = byteArrayOf(
        0x21, 0x0A, 0x00,
        0xC3.toByte(), 0x35, 0x32, 0x00, 0x00, 0x00, 0x02, 0x00,
        0xFE.toByte(), 0x01
    )

    /** Команда полного стирания флеша 1 МБ (W806/Air103 — w80xflash). */
    val ERASE_CMD_1M = byteArrayOf(
        0x21, 0x0A, 0x00,
        0xE2.toByte(), 0x25, 0x32, 0x00, 0x00, 0x00, 0x02, 0x00,
        0xFE.toByte(), 0x00
    )

    /** Команда перезагрузки платы после прошивки. */
    val REBOOT_CMD = byteArrayOf(
        0x21, 0x06, 0x00,
        0xC7.toByte(), 0x7C, 0x3F, 0x00, 0x00, 0x00
    )

    /** Кадры смены скорости для каждой поддерживаемой скорости. */
    val BAUD_CMDS: Map<Int, ByteArray> = linkedMapOf(
        115200 to byteArrayOf(
            0x21, 0x0A, 0x00, 0x97.toByte(), 0x4B, 0x31, 0x00, 0x00, 0x00, 0x00, 0xC2.toByte(), 0x01, 0x00
        ),
        460800 to byteArrayOf(
            0x21, 0x0A, 0x00, 0x07, 0x00, 0x31, 0x00, 0x00, 0x00, 0x00, 0x08, 0x07, 0x00
        ),
        921600 to byteArrayOf(
            0x21, 0x0A, 0x00, 0x5D, 0x50, 0x31, 0x00, 0x00, 0x00, 0x00, 0x10, 0x0E, 0x00
        ),
        1000000 to byteArrayOf(
            0x21, 0x0A, 0x00, 0x5E, 0x3D, 0x31, 0x00, 0x00, 0x00, 0x00, 0x40, 0x42, 0x0F, 0x00
        ),
        2000000 to byteArrayOf(
            0x21, 0x0A, 0x00, 0xEF.toByte(), 0x2A, 0x31, 0x00, 0x00, 0x00, 0x00, 0x80.toByte(), 0x84.toByte(), 0x1E, 0x00
        )
    )

    /**
     * CRC-16/XMODEM (полином 0x1021, старт 0x0000, старшим битом вперёд) —
     * именно этот CRC используется в блоках XMODEM.
     * Тест-вектор: crc16("123456789") == 0x31C3.
     */
    fun crc16(data: ByteArray, from: Int = 0, length: Int = data.size): Int {
        var crc = 0
        val end = from + length
        for (i in from until end) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            var j = 0
            while (j < 8) {
                crc = if (crc and 0x8000 != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
                j++
            }
        }
        return crc
    }

    /** Байты в HEX для лога. */
    fun toHex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it) }
}
