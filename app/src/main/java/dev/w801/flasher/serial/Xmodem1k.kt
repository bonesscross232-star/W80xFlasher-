package dev.w801.flasher.serial

import java.io.InputStream

/**
 * Передатчик XMODEM-1K — повторяет поведение XMODEM1k из python-библиотеки
 * xmodem (tehmaze/xmodem), которой пользуется официальный flash.py:
 *
 *  - старт: ждать NAK (режим контрольной суммы) или 'C' (режим CRC16);
 *    CAN CAN или EOT на старте — отмена; до 16 ошибок;
 *  - данные: пакеты [STX][номер][~номер][1024 байта][CRC16 BE],
 *    последний блок дополняется 0x1A до 1024 байт;
 *  - NAK/таймаут — повтор того же блока (до 16 раз); номер блока
 *    инкрементируется по модулю 256;
 *  - завершение: EOT, ждать ACK, при отказе пересылать EOT (до 16 раз);
 *    при исчерпании попыток посылается CAN CAN (abort).
 *
 * Отличие от слепого повторения python-версии — диагностика: ответы платы,
 * не являющиеся ACK/NAK, логируются через [onEvent] и считаются отдельно.
 * Несколько таких ответов подряд (мусор, 'C', статус-буква загрузчика)
 * означают, что загрузчик вышел из XMODEM (отклонил образ) — передача
 * прекращается быстро, а не после 16 бесполезных повторов, и в
 * [SendResult.note] попадает точная причина.
 */
class Xmodem1k(
    private val readByte: (Int) -> Int,
    private val write: (ByteArray) -> Unit,
    private val onProgress: (ackedBytes: Long, totalBytes: Long) -> Unit,
    /** Диагностический журнал происходящего в протоколе (только нештатные события). */
    private val onEvent: ((String) -> Unit)? = null
) {

    companion object {
        const val BLOCK = 1024
        const val MAX_RETRIES = 16
        const val PAD: Byte = 0x1A   // стандартное заполнение XMODEM (CPMEOF)

        /**
         * Сколько подряд ответов «не ACK и не NAK» считать выходом
         * приёмника из режима XMODEM. Двойку-тройку перекрывают возможные
         * остаточные 'C' в буфере моста, дальше — только отказ приёмника.
         */
        const val RECEIVER_LOST_STREAK = 4
    }

    /** Результат передачи: ok — успех; note — причина отказа для лога/UI. */
    data class SendResult(val ok: Boolean, val note: String)

    private fun log(msg: String) {
        onEvent?.invoke(msg)
    }

    private fun abort() {
        try {
            write(byteArrayOf(W80xProtocol.CAN.toByte(), W80xProtocol.CAN.toByte()))
        } catch (_: Exception) {
        }
    }

    /** Человекочитательное имя байта-ответа: «0x44 ('D')». */
    private fun describe(b: Int): String =
        if (b in 0x20..0x7E) "0x%02X ('%c')".format(b, b) else "0x%02X".format(b)

    /**
     * Отправить файл.
     * @param totalBytes размер файла — только для индикации прогресса.
     * @return [SendResult]: ok=true при успешном завершении (EOT подтверждён ACK).
     */
    fun send(input: InputStream, totalBytes: Long): SendResult {
        // --- стартовая последовательность: NAK (сумма) или 'C' (CRC) ---
        var crcMode = false
        var errors = 0
        var cancel = 0
        var started = false
        while (!started) {
            val c = readByte(1000)
            when (c) {
                W80xProtocol.NAK -> {
                    crcMode = false
                    started = true
                }
                W80xProtocol.CHAR_C -> {
                    crcMode = true
                    started = true
                }
                W80xProtocol.CAN -> {
                    cancel++
                    if (cancel >= 2) {
                        log("Плата отменила передачу на старте (CAN×2)")
                        return SendResult(false, "плата отменила передачу (CAN×2) на старте")
                    }
                }
                W80xProtocol.EOT -> {
                    log("На старте получен EOT — плата не готова принимать")
                    return SendResult(false, "на старте получен EOT")
                }
                else -> {
                    if (c >= 0) log("Старт: неожиданный байт ${describe(c)} — жду 'C'/NAK дальше")
                    errors++
                    if (errors > MAX_RETRIES) {
                        abort()
                        return SendResult(false, "нет приглашения 'C' от платы после $errors попыток")
                    }
                }
            }
        }

        // --- передача данных ---
        if (totalBytes <= 0L) {
            abort()
            return SendResult(false, "пустой файл")
        }

        val buf = ByteArray(BLOCK)
        val tailSize = if (crcMode) 2 else 1
        val packet = ByteArray(3 + BLOCK + tailSize)
        packet[0] = W80xProtocol.STX.toByte()
        var sequence = 1
        var acked = 0L
        var remaining = totalBytes

        while (remaining > 0L) {
            val expected = minOf(BLOCK.toLong(), remaining).toInt()
            val n = readBlock(input, buf, expected)
            if (n != expected) {
                abort()
                return SendResult(false, "не удалось прочитать файл (обрыв на блоке $sequence)")
            }

            // Последний неполный блок дополняется стандартным CPMEOF (0x1A).
            for (i in n until BLOCK) buf[i] = PAD
            remaining -= n

            var retries = 0
            var lostStreak = 0
            var lastLost = -1
            var blockDone = false
            while (!blockDone) {
                packet[1] = sequence.toByte()
                packet[2] = (0xFF - sequence).toByte()
                System.arraycopy(buf, 0, packet, 3, BLOCK)
                if (crcMode) {
                    val crc = W80xProtocol.crc16(buf, 0, BLOCK)
                    packet[3 + BLOCK] = (crc ushr 8).toByte()
                    packet[4 + BLOCK] = (crc and 0xFF).toByte()
                } else {
                    var sum = 0
                    for (i in 0 until BLOCK) sum += buf[i].toInt() and 0xFF
                    packet[3 + BLOCK] = (sum and 0xFF).toByte()
                }
                write(packet)
                val resp = readByte(1000)
                if (resp == W80xProtocol.ACK) {
                    acked += n
                    onProgress(acked, totalBytes)
                    blockDone = true
                } else if (resp == W80xProtocol.NAK) {
                    retries++
                    lostStreak = 0
                    log("Блок $sequence: NAK — повторяю блок")
                    if (retries > MAX_RETRIES) {
                        abort()
                        return SendResult(false, "плата запросила повтор блока $sequence $retries раз — связь неустойчива")
                    }
                } else {
                    retries++
                    lostStreak++
                    lastLost = resp
                    log(
                        if (resp < 0) "Блок $sequence: нет ответа за 1 с (повтор $retries)"
                        else "Блок $sequence: вместо ACK — ${describe(resp)} (повтор $retries)"
                    )
                    if (lostStreak >= RECEIVER_LOST_STREAK) {
                        abort()
                        val what = if (lastLost < 0) "тишина" else describe(lastLost)
                        return SendResult(
                            false,
                            "плата перестала подтверждать блоки (ответ: $what, подряд $lostStreak) — " +
                                "загрузчик отклонил образ или вышел из режима приёма"
                        )
                    }
                    if (retries > MAX_RETRIES) {
                        abort()
                        return SendResult(false, "блок $sequence не подтверждён после $retries попыток")
                    }
                }
            }
            sequence = (sequence + 1) and 0xFF
        }

        // Не допускаем тихую передачу файла, который длиннее заявленного размера.
        if (input.read() != -1) {
            abort()
            return SendResult(false, "файл длиннее заявленного размера")
        }

        // --- конец передачи: EOT -> ACK ---
        var eotRetries = 0
        var eotLost = 0
        while (true) {
            write(byteArrayOf(W80xProtocol.EOT.toByte()))
            val resp = readByte(1000)
            if (resp == W80xProtocol.ACK) return SendResult(true, "")
            eotRetries++
            if (resp == W80xProtocol.NAK) {
                // штатный XMODEM: NAK на EOT = «повтори EOT»
                eotLost = 0
                log("EOT: NAK — повторяю завершение")
            } else {
                eotLost++
                log(
                    if (resp < 0) "EOT: нет ответа за 1 с (попытка $eotRetries)"
                    else "EOT: вместо ACK — ${describe(resp)} (попытка $eotRetries)"
                )
                if (eotLost >= RECEIVER_LOST_STREAK) {
                    abort()
                    return SendResult(
                        false,
                        "плата не подтвердила конец передачи (отвечает ${describe(resp)}) — " +
                            "загрузчик не завершил запись образа"
                    )
                }
            }
            if (eotRetries > MAX_RETRIES) {
                abort()
                return SendResult(false, "EOT не подтверждён после $eotRetries попыток")
            }
        }
    }

    /** Прочитать ровно requested байт; корректно обрабатывает короткие чтения InputStream. */
    private fun readBlock(input: InputStream, buf: ByteArray, requested: Int): Int {
        var total = 0
        while (total < requested) {
            val n = input.read(buf, total, requested - total)
            if (n < 0) break
            if (n == 0) {
                val one = input.read()
                if (one < 0) break
                buf[total++] = one.toByte()
            } else {
                total += n
            }
        }
        return total
    }
}
