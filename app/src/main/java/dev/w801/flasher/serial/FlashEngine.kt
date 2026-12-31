package dev.w801.flasher.serial

import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.InputStream

/**
 * Движок прошивки W80x (W801/W806) — оркестрирует фазы протокола ROM-загрузчика
 * точно в порядке официального tools/wm/flash.py (wm_iot_sdk):
 *
 *   подготовка 115200 -> сброс(RTS)+синхронизация 0x1B (5 подряд 'C')
 *   -> [стирание флеша] -> [смена скорости] -> XMODEM-1K -> reboot + импульс RTS.
 *
 * Для этапа «Первичное программирование» есть многообразный сценарий
 * [flashFirstBoot] (загрузчик + таблица разделов) — как последовательные
 * -i у официального flash.py: между образами повторная синхронизация
 * без сброса (как sync_device() в flash.py).
 *
 * Кадр стирания зависит от объёма флеша платы (2 МБ у W801, 1 МБ у W806)
 * и передаётся снаружи (см. [flashFile]).
 *
 * На время работы фоновый поток чтения монитора приостанавливается
 * (см. SerialConnection.pauseReader), байты читает движок через [PortReader].
 *
 * Отличия от flash.py, добавленные для удобства:
 *  - автоматический повтор сброса, пока не появится ответ загрузчика;
 *  - если повышенная скорость не принята — автоматический откат на 115200
 *    и повторная передача (без повторного стирания);
 *  - если плата не подтвердила приём файла — автоматический повтор после
 *    сброса: при стёртом адресе 0x0 чип входит в ROM-загрузчик и принимает
 *    полный .fls (фабричная запись) — закрывает случай, когда в RAM платы
 *    ещё работал старый загрузчик, отклонивший образ новой разметки;
 *  - подсказка про кнопку BOOT, если загрузчик не отвечает более 3 с.
 */
class FlashEngine(
    private val conn: SerialConnection,
    private val log: (String) -> Unit,
    private val onProgress: (FlashProgress) -> Unit
) {

    enum class Phase { RESET, SYNC, ERASE, BAUD, TRANSFER, REBOOT, DONE, FAILED }

    data class FlashProgress(
        val phase: Phase,
        val message: String = "",
        val bytesDone: Long = 0,
        val bytesTotal: Long = 0,
        val speedBps: Long = 0
    )

    class FlashException(message: String) : Exception(message)

    /** Образ этапа первичного программирования (загрузчик или таблица разделов). */
    data class FirstBootImage(
        /** Подпись для лога, например «bootloader_Secboot_Va.2.img». */
        val label: String,
        /** Открывает поток образа (может вызываться повторно). */
        val openStream: () -> InputStream,
        /** Размер образа в байтах (с его 64-байтовым заголовком). */
        val size: Long
    )

    private var reader: PortReader? = null

    // ------------------------------------------------------------------ публичные сценарии

    /**
     * Полная прошивка файла.
     * @param openStream открывает поток файла прошивки (может вызываться повторно).
     * @param size размер файла.
     * @param erase стереть флеш перед передачей (как флаг -e у flash.py).
     * @param baud скорость передачи (115200 — без смены; 460800/921600/1000000/2000000 — со сменой).
     * @param eraseCmd кадр полного стирания флеша для этой платы
     *        (W80xProtocol.ERASE_CMD_2M для W800/W801, ERASE_CMD_1M для W806).
     */
    suspend fun flashFile(
        openStream: () -> InputStream,
        size: Long,
        erase: Boolean,
        baud: Int,
        eraseCmd: ByteArray
    ) {
        begin()
        try {
            preparePort()
            syncWithReset()

            if (erase) eraseFlash(eraseCmd)
            if (baud != W80xProtocol.BASE_BAUD) switchBaud(baud)

            var result = attemptTransfer(openStream, size)
            if (!result.ok && baud != W80xProtocol.BASE_BAUD) {
                // повышенная скорость не принята — откат на базовую и повтор
                log("Скорость $baud не принята — возврат на ${W80xProtocol.BASE_BAUD} и повтор")
                onProgress(FlashProgress(Phase.SYNC, "Возврат на ${W80xProtocol.BASE_BAUD} бод…"))
                conn.setBaud(W80xProtocol.BASE_BAUD)
                delay(100)
                reader = PortReader(conn.port!!)
                syncWithReset(20000)
                result = attemptTransfer(openStream, size)
            }
            if (!result.ok) {
                // Плата не подтвердила приём. Частая причина: в RAM платы ещё работает
                // СТАРЫЙ загрузчик (Secboot V0.6), который не принимает образы новой
                // разметки SDK. После сброса с пустой/стёртой флеш (адрес 0x0) чип
                // попадает в ROM-загрузчик — он принимает полный .fls (фабричная
                // запись). Пробуем один раз заново: сброс + синхронизация + передача.
                log("Повтор после сброса платы: Flash по адресу 0x0 пуст → чип войдёт в ROM-загрузчик")
                onProgress(FlashProgress(Phase.SYNC, "Повтор через ROM-загрузчик…"))
                syncWithReset(30000)
                result = attemptTransfer(openStream, size)
            }
            if (!result.ok) {
                val hint = if (result.note.isNotEmpty()) " (${result.note})" else ""
                throw FlashException(
                    "Плата не подтвердила приём файла$hint. Если Flash уже стёрта — " +
                        "сбросьте плату (кнопка RST или RTS-импульс в мониторе) и повторите: " +
                        "пустой адрес 0x0 переводит чип в ROM-загрузчик, который принимает " +
                        "полный образ .fls. Если на плате старый Secboot V0.6 — используйте " +
                        "демо-мигалку или «Первичное программирование» после сброса."
                )
            }

            onProgress(FlashProgress(Phase.REBOOT, "Перезагрузка платы…"))
            log("Команда перезагрузки: ${W80xProtocol.toHex(W80xProtocol.REBOOT_CMD)}")
            try {
                conn.write(W80xProtocol.REBOOT_CMD)
            } catch (e: Exception) {
                log("Не удалось отправить reboot-команду: ${e.message}")
            }
            delay(100)
            resetPulse()

            onProgress(FlashProgress(Phase.DONE, "Прошивка завершена"))
            log("Готово! Плата перезагружена с новой прошивкой.")
        } finally {
            finish()
        }
    }

    /**
     * Тест связи: сброс + синхронизация + импульс RTS.
     * @return баннер загрузчика (например, "Secboot Va.2").
     */
    suspend fun flashTest(): String {
        begin()
        try {
            preparePort()
            val banner = syncWithReset()
            onProgress(FlashProgress(Phase.REBOOT, "Тест завершён — перезагрузка…"))
            resetPulse()
            onProgress(FlashProgress(Phase.DONE, "Связь с загрузчиком в порядке"))
            return banner
        } finally {
            finish()
        }
    }

    /**
     * Полное стирание Flash без прошивки: сброс + синхронизация + стирание,
     * затем команда reboot и импульс RTS — как запуск flash.py только с -e.
     */
    suspend fun fullErase(eraseCmd: ByteArray) {
        begin()
        try {
            preparePort()
            syncWithReset()
            eraseFlash(eraseCmd)

            onProgress(FlashProgress(Phase.REBOOT, "Перезагрузка платы…"))
            log("Команда перезагрузки: ${W80xProtocol.toHex(W80xProtocol.REBOOT_CMD)}")
            try {
                conn.write(W80xProtocol.REBOOT_CMD)
            } catch (e: Exception) {
                log("Не удалось отправить reboot-команду: ${e.message}")
            }
            delay(100)
            resetPulse()

            onProgress(FlashProgress(Phase.DONE, "Стирание завершено"))
            log("Готово! Flash полностью стёрт, плата перезагружена.")
        } finally {
            finish()
        }
    }

    /**
     * Первичное программирование: несколько образов подряд, как последовательные
     * -i у официального flash.py (tools/wm/flash.py):
     *
     *   подготовка -> сброс+синхронизация -> [стирание] -> [смена скорости]
     *   -> образ 1 (XMODEM-1K) -> повторная синхронизация БЕЗ сброса
     *   -> образ 2 (XMODEM-1K) -> … -> reboot + импульс RTS.
     *
     * Между образами НЕ дёргается RTS: после EOT загрузчик сам возвращается
     * к ожиданию следующего образа и снова шлёт 'C' (sync_device у flash.py:
     * слушать 'C', в тишину отправлять ESC). Завершающий reboot отправляется
     * один раз, после последнего образа.
     */
    suspend fun flashFirstBoot(
        images: List<FirstBootImage>,
        erase: Boolean,
        baud: Int,
        eraseCmd: ByteArray
    ) {
        if (images.isEmpty()) throw FlashException("Список образов первичного программирования пуст")
        begin()
        try {
            preparePort()
            syncWithReset()

            if (erase) eraseFlash(eraseCmd)
            if (baud != W80xProtocol.BASE_BAUD) switchBaud(baud)

            for ((index, image) in images.withIndex()) {
                log("Образ ${index + 1}/${images.size}: ${image.label} (${image.size} байт)")
                if (index > 0) syncQuiet()
                val result = attemptTransfer(image.openStream, image.size)
                if (!result.ok) throw FlashException(
                    "Плата не подтвердила приём образа «${image.label}»" +
                        (if (result.note.isNotEmpty()) " (${result.note})" else "")
                )
            }

            onProgress(FlashProgress(Phase.REBOOT, "Перезагрузка платы…"))
            log("Команда перезагрузки: ${W80xProtocol.toHex(W80xProtocol.REBOOT_CMD)}")
            try {
                conn.write(W80xProtocol.REBOOT_CMD)
            } catch (e: Exception) {
                log("Не удалось отправить reboot-команду: ${e.message}")
            }
            delay(100)
            resetPulse()

            onProgress(FlashProgress(Phase.DONE, "Первичное программирование завершено"))
            log("Готово! Образы записаны, плата перезагружена.")
        } finally {
            finish()
        }
    }

    // ------------------------------------------------------------------ фазы

    private fun begin() {
        conn.pauseReader()
        val p = conn.port ?: throw FlashException("Порт не подключён")
        reader = PortReader(p)
    }

    private fun finish() {
        try {
            conn.setRts(false)
            conn.setDtr(false)
        } catch (_: Exception) {
        }
        conn.resumeReader()
    }

    private suspend fun preparePort() {
        onProgress(FlashProgress(Phase.RESET, "Подготовка порта ${W80xProtocol.BASE_BAUD} бод…"))
        if (conn.currentBaud != W80xProtocol.BASE_BAUD) {
            conn.setBaud(W80xProtocol.BASE_BAUD)
            delay(50)
        }
        conn.setDtr(false)
        conn.setRts(false)
        delay(50)
    }

    /**
     * Сброс + синхронизация: как try_reset_device() + sync_device() из flash.py.
     * Каждый раунд: импульс RTS, ESC-спам, AT+RST, ESC, "reboot", ESC;
     * затем ждём SYNC_THRESHOLD подряд 'C' (баннер копим для показа).
     */
    private suspend fun syncWithReset(totalMs: Long = 45000): String {
        onProgress(FlashProgress(Phase.SYNC, "Сброс и синхронизация (0x1B каждые 10 мс)…"))
        log("Ищу загрузчик: сброс RTS + запросы 0x1B (как try_reset_device из flash.py)")

        val rd = reader!!
        val start = SystemClock.elapsedRealtime()
        var hintShown = false
        val banner = StringBuilder()

        while (SystemClock.elapsedRealtime() - start < totalMs) {
            currentCoroutineContext().ensureActive()

            if (!hintShown && SystemClock.elapsedRealtime() - start > 3000) {
                log("Ответа пока нет. Если плата не входит в загрузчик сама: удерживайте кнопку BOOT, коротко нажмите RESET и отпустите BOOT.")
                hintShown = true
            }

            resetRound(rd)

            var cnt = 0
            banner.setLength(0)
            val t0 = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - t0 < 3000) {
                currentCoroutineContext().ensureActive()
                val b = rd.readByte(10)
                if (b < 0) {
                    // тишина — продолжаем дёргать загрузчик ESC-ом каждые ~10 мс
                    conn.write(byteArrayOf(W80xProtocol.ESC.toByte()))
                    continue
                }
                if (b == W80xProtocol.CHAR_C || b == 0x50) {
                    cnt++
                    if (cnt >= W80xProtocol.SYNC_THRESHOLD) {
                        val s = banner.toString().trim()
                        if (s.isNotEmpty()) log("Загрузчик ответил: $s")
                        log("Синхронизация установлена (получено $cnt символов C/P подряд)")
                        onProgress(FlashProgress(Phase.SYNC, "Загрузчик на связи"))
                        return s
                    }
                } else {
                    cnt = 0
                    if (b in 0x20..0x7E || b == 0x0A || b == 0x0D) banner.append(b.toChar())
                }
            }
        }
        throw FlashException(
            "Не дождался ответа secboot за ${totalMs / 1000} с. Проверьте: кабель и питание платы, " +
                "что CH340 определён, кнопку BOOT (удерживать при сбросе)."
        )
    }

    /** Один раунд попыток сброса — повторяет try_reset_device() из flash.py. */
    private suspend fun resetRound(rd: PortReader) {
        conn.setDtr(false)
        conn.setRts(true)     // сброс
        delay(10)
        conn.setDtr(true)
        conn.setRts(false)    // запуск
        delay(10)
        conn.setDtr(false)
        rd.drain()

        sendEsc(20)
        // сброс AT-командой — на случай прошивки с AT-интерфейсом
        try {
            conn.write("AT+RST\r\n".toByteArray())
        } catch (_: Exception) {
        }
        sendEsc(20)
        // сброс CLI-командой — на случай SDK-прошивки
        try {
            conn.write("reboot\r\n".toByteArray())
        } catch (_: Exception) {
        }
        sendEsc(50)
    }

    /**
     * Повторная синхронизация без сброса — как sync_device() из flash.py:
     * слушаем порт (таймаут чтения 1 с), в тишину отправляем ESC, ждём
     * SYNC_THRESHOLD подряд 'C'/'P'. Между образами первичного
     * программирования загрузчик сам возвращается к ожиданию образа.
     */
    private suspend fun syncQuiet(totalMs: Long = 20000) {
        val rd = reader!!
        log("Синхронизация перед следующим образом (без сброса)…")
        val start = SystemClock.elapsedRealtime()
        var cnt = 0
        while (SystemClock.elapsedRealtime() - start < totalMs) {
            currentCoroutineContext().ensureActive()
            val b = rd.readByte(1000)
            if (b < 0) {
                sendEsc(300)      // тишина: 30 ESC, как send_esc(30) у flash.py
                continue
            }
            if (b == W80xProtocol.CHAR_C || b == 0x50) {
                cnt++
                if (cnt >= W80xProtocol.SYNC_THRESHOLD) return
            } else {
                cnt = 0
            }
        }
        throw FlashException("Не дождался 'C' от загрузчика перед следующим образом")
    }

    /** Короткий импульс RTS (сброс -> запуск) — как reset_device() из flash.py. */
    private suspend fun resetPulse() {
        conn.setDtr(false)
        conn.setRts(true)
        delay(10)
        conn.setDtr(true)
        conn.setRts(false)
        delay(10)
        conn.setDtr(false)
    }

    private suspend fun sendEsc(ms: Int) {
        repeat(ms / 10) {
            try {
                conn.write(byteArrayOf(W80xProtocol.ESC.toByte()))
            } catch (_: Exception) {
                return
            }
            delay(10)
        }
    }

    /** Стирание флеша: кадр для объёма флеша платы, затем ждём 5 подряд 'C'. */
    private suspend fun eraseFlash(eraseCmd: ByteArray) {
        val rd = reader!!
        onProgress(FlashProgress(Phase.ERASE, "Стирание флеша…"))
        log("Стирание флеша: ${W80xProtocol.toHex(eraseCmd)}")

        conn.write(eraseCmd)
        delay(100)          // аналогично empty_read(): вычитываем накопленное
        rd.drain()

        val start = SystemClock.elapsedRealtime()
        var cnt = 0
        var lastSec = -1L
        while (true) {
            currentCoroutineContext().ensureActive()
            val b = rd.readByte(100)
            if (b >= 0) {
                if (b == W80xProtocol.CHAR_C || b == 0x50) {
                    cnt++
                    if (cnt >= W80xProtocol.SYNC_THRESHOLD) break
                } else {
                    // Баннеры и случайные байты не должны срывать стирание:
                    // как wm_tool, сбрасываем серию и продолжаем ждать C/P.
                    cnt = 0
                    log("erase: посторонний байт 0x%02X — игнорирую".format(b))
                }
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed > 60000) throw FlashException("Таймаут стирания (60 с)")
            val sec = elapsed / 1000
            if (sec != lastSec) {
                lastSec = sec
                onProgress(FlashProgress(Phase.ERASE, "Стирание… $sec с"))
            }
        }
        log("Флеш стёрт")
    }

    /** Смена скорости: даём загрузчику время применить команду до и после перенастройки USB-UART. */
    private suspend fun switchBaud(baud: Int) {
        val cmd = W80xProtocol.BAUD_CMDS[baud]
            ?: throw FlashException("Неподдерживаемая скорость: $baud")
        onProgress(FlashProgress(Phase.BAUD, "Переключение на $baud бод…"))
        log("Смена скорости: ${W80xProtocol.toHex(cmd)} -> $baud бод")
        conn.write(cmd)
        delay(75)
        conn.setBaud(baud)
        delay(75)
        reader?.drain()
    }

    /** Одна попытка XMODEM-передачи файла: ok + причина отказа для диагностики. */
    private suspend fun attemptTransfer(openStream: () -> InputStream, size: Long): Xmodem1k.SendResult {
        val rd = reader!!
        // Синхронизация/erase могут оставить лишние C/P в программном или USB-буфере.
        // Сбрасываем их до старта XMODEM, чтобы старый C не был принят за ACK блока.
        rd.drain()
        try {
            conn.port?.purgeHwBuffers(false, true)
            log("XMODEM: аппаратный RX-буфер очищен")
        } catch (_: UnsupportedOperationException) {
            log("XMODEM: драйвер не поддерживает purgeHwBuffers; очищен только буфер приложения")
        } catch (e: Exception) {
            log("XMODEM: аппаратная очистка RX недоступна: " + e.message + "; продолжаю с программной очисткой")
        }
        onProgress(FlashProgress(Phase.TRANSFER, "Передача файла (XMODEM-1K)…"))
        log("Передача файла: $size байт, XMODEM-1K, блоки 1024 байта, CRC16")

        val start = SystemClock.elapsedRealtime()
        var lastEmit = 0L
        val modem = Xmodem1k(
            readByte = { timeout -> rd.readByte(timeout) },
            write = { bytes -> conn.write(bytes, 3000) },
            onProgress = { done, total ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastEmit >= 250 || done >= total) {
                    lastEmit = now
                    val speed = if (now > start && done > 0) done * 1000 / (now - start) else 0
                    onProgress(FlashProgress(Phase.TRANSFER, "Передача…", done, total, speed))
                }
            },
            onEvent = { msg -> log("XMODEM: $msg") }
        )
        val stream = try {
            openStream()
        } catch (e: Exception) {
            log("Не удалось открыть файл: ${e.message}")
            return Xmodem1k.SendResult(false, "не удалось открыть файл: ${e.message}")
        }
        return stream.use { modem.send(it, size) }
    }
}
