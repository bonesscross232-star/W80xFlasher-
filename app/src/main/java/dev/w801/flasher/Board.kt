package dev.w801.flasher

import dev.w801.flasher.serial.W80xProtocol

/** Светодиод платы: подпись, пин и альтернативные функции. */
data class LedPin(val label: String, val pin: String, val func: String)

/**
 * Профиль поддерживаемой платы (кит WinnerMicro W800-семейства).
 *
 * От платы зависят: объём флеша (лимит файла прошивки), кадр команды стирания
 * (у W800/W801 — 2 МБ, у W806 — 1 МБ) и карта демо-светодиодов.
 * Сам протокол ROM-загрузчика (синхронизация 0x1B, XMODEM-1K, смена скорости,
 * reboot) у семейства одинаковый.
 *
 * Разметка Flash прошивок WM IoT SDK одинакова для обеих плат: загрузчик
 * @0x8002000, таблица разделов @0xE000, раздел app @0x800F000 (у старого
 * Secboot V0.6 приложение было @0x80D0000 / @0x8010000 — см. предупреждение
 * о несовпадении адреса в MainActivity).
 */
data class BoardProfile(
    val id: String,
    /** Название в спиннере выбора платы. */
    val displayName: String,
    /** Краткая строка о чипе — для лога. */
    val chipLine: String,
    /** Объём флеша в байтах (лимит файла прошивки). */
    val flashBytes: Long,
    /** Кадр полного стирания флеша для этой платы. */
    val eraseCmd: ByteArray,
    /** XIP-адрес раздела app таблицы разделов SDK — для проверки парности образа. */
    val appFlashAddr: Long,
    /** Демо-светодиоды кита (таблица в карточке «Светодиоды»). */
    val leds: List<LedPin>,
    /** Примечание к таблице светодиодов. */
    val ledNote: String
) {
    /** Объём флеша человекочитаемо, например «2 МБ». */
    val flashLabel: String
        get() = if (flashBytes >= 1024L * 1024) "${flashBytes / (1024L * 1024)} МБ"
        else "${flashBytes / 1024} КБ"
}

object Boards {

    /** HLK-W801-KIT v1.1: W801 (XT804), 2 МБ flash, CH340, 7 демо-светодиодов. */
    val W801 = BoardProfile(
        id = "w801",
        displayName = "W801 (HLK-W801-KIT, 2 МБ)",
        chipLine = "W801 (XT804), 2 МБ flash, 288 КБ RAM",
        flashBytes = 2L * 1024 * 1024,
        eraseCmd = W80xProtocol.ERASE_CMD_2M,
        appFlashAddr = 0x0800F000L,
        leds = listOf(
            LedPin("LED1", "PB5", "GPIO (LED_BUILTIN_1)"),
            LedPin("LED2", "PB25", "ШИМ PWM3 (LED_BUILTIN_2)"),
            LedPin("LED3", "PB26", "GPIO, возможен PWM4 (LED_BUILTIN_3)"),
            LedPin("LED4", "PB18", "GPIO (LED_BUILTIN_4)"),
            LedPin("LED5", "PB17", "GPIO (LED_BUILTIN_5)"),
            LedPin("LED6", "PB16", "ШИМ PWM4 (LED_BUILTIN_6)"),
            LedPin("LED7", "PB11", "GPIO (LED_BUILTIN_7)")
        ),
        ledNote = "PB25 (LED2) и PB16 (LED6) выведены на аппаратный ШИМ: PWM3 и PWM4 " +
            "соответственно (PB26 также может PWM4). Примеры кода blink и ШИМ — в README проекта."
    )

    /** HLK-W806-KIT: W806 (XT804, QFN56), 1 МБ flash, CH340, 3 демо-светодиода (все ШИМ). */
    val W806 = BoardProfile(
        id = "w806",
        displayName = "W806 (HLK-W806-KIT, 1 МБ)",
        chipLine = "W806 (XT804, QFN56), 1 МБ flash, 288 КБ RAM",
        flashBytes = 1L * 1024 * 1024,
        eraseCmd = W80xProtocol.ERASE_CMD_1M,
        appFlashAddr = 0x0800F000L,
        leds = listOf(
            LedPin("LED1", "PB0", "ШИМ PWM0 (LED_BUILTIN_1)"),
            LedPin("LED2", "PB1", "ШИМ PWM1 (LED_BUILTIN_2)"),
            LedPin("LED3", "PB2", "ШИМ PWM2 (LED_BUILTIN_3)")
        ),
        ledNote = "Все три светодиода HLK-W806-KIT подключены к ШИМ-каналам " +
            "(PB0 = PWM0, PB1 = PWM1, PB2 = PWM2) — analogWrite() работает на каждом. " +
            "Примеры кода — в README проекта."
    )

    val ALL = listOf(W801, W806)

    /** Профиль по идентификатору; неизвестный/отсутствующий — W801 (как раньше). */
    fun byId(id: String?): BoardProfile = ALL.firstOrNull { it.id == id } ?: W801
}
