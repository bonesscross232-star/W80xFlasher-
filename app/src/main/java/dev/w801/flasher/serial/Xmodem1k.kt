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
 *  - на любой ответ, кроме ACK, пакет пересылается (до 16 раз);
 *    номер блока инкрементируется по модулю 256;
 *  - завершение: EOT, ждать ACK, при отказе пересылать EOT (до 16 раз);
 *    при исчерпании попыток посылается CAN CAN (abort).
 */
class Xmodem1k(
    private val readByte: (Int) -> Int,
    private val write: (ByteArray) -> Unit,
    private val onProgress: (ackedBytes: Long, totalBytes: Long) -> Unit
) {

    companion object {
        const val BLOCK = 1024
        const val MAX_RETRIES = 16
        const val PAD: Byte = 0x1A   // стандартное заполнение XMODEM (CPMEOF)
    }

    private fun abort() {
        try {
            write(byteArrayOf(W80xProtocol.CAN.toByte(), W80xProtocol.CAN.toByte()))
        } catch (_: Exception) {
        }
    }

    /**
     * Отправить файл.
     * @param totalBytes размер файла — только для индикации прогресса.
     * @return true при успешном завершении (EOT подтверждён ACK).
     */
    fun send(input: InputStream, totalBytes: Long): Boolean {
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
                    if (cancel >= 2) return false
                }
                W80xProtocol.EOT -> return false
                else -> {
                    errors++
                    if (errors > MAX_RETRIES) {
                        abort()
                        return false
                    }
                }
            }
        }

        // --- передача данных ---
        if (totalBytes <= 0L) {
            abort()
            return false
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
                return false
            }

            // Последний неполный блок дополняется стандартным CPMEOF (0x1A).
            for (i in n until BLOCK) buf[i] = PAD
            remaining -= n

            var retries = 0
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
                if (readByte(1000) == W80xProtocol.ACK) {
                    acked += n
                    onProgress(acked, totalBytes)
                    blockDone = true
                } else {
                    retries++
                    if (retries > MAX_RETRIES) {
                        abort()
                        return false
                    }
                }
            }
            sequence = (sequence + 1) and 0xFF
        }

        // Не допускаем тихую передачу файла, который длиннее заявленного размера.
        if (input.read() != -1) {
            abort()
            return false
        }

        // --- конец передачи: EOT -> ACK ---
        var eotRetries = 0
        while (true) {
            write(byteArrayOf(W80xProtocol.EOT.toByte()))
            if (readByte(1000) == W80xProtocol.ACK) return true
            eotRetries++
            if (eotRetries > MAX_RETRIES) {
                abort()
                return false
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
