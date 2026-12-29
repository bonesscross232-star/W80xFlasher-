package dev.w801.flasher.serial

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/**
 * Приём дампа Flash платы W80x по протоколу WDMP v1
 * (см. firmware/read_flash_test/README.md — формат кадра и управление
 * потоком).
 *
 * Схема владения портом повторяет FlashEngine: фоновый поток чтения монитора
 * приостанавливается (SerialConnection.pauseReader), портом единолично
 * владеет движок и читает байты через асинхронный USB-читатель
 * (AsyncSerialReader: запросы к IN-endpoint стоят в ядре постоянно, поэтому
 * непрерывный поток DATA-кадров не теряется в паузах приложения); если мост
 * не даёт такого доступа — через синхронный PortReader в режиме непрерывного
 * чтения (выделенный поток держит port.read() и очередь чанков, поэтому паузы
 * обработки кадра тоже не оставляют мост без запроса на чтение). По
 * окончании чтение
 * монитора возобновляется. Текстовый режим и бинарный приём не смешиваются:
 * пока идёт приём, сырые байты в текст монитора не попадают.
 *
 * Данные пишутся в OutputStream потоково, кадр за кадром — полный дамп
 * не накапливается в памяти. Каждый кадр проверяется (CRC16 заголовка,
 * CRC32 блока, непрерывность seq/addr, дубликаты и пропуски ловятся по seq).
 * Приём считается успешным только после END-кадра, в котором сошлись общий
 * размер и общая CRC32. При любой ошибке, таймауте, потере соединения или
 * отмене частичный файл удаляется и файл не выдаётся за полноценный дамп.
 *
 * Протокол рассчитан на будущее возобновление: каждый DATA-кадр несёт
 * абсолютный addr, так что продолжение с нужного смещения не потребует
 * менять формат кадра.
 */
class DumpEngine(
    private val conn: SerialConnection,
    private val sink: (String) -> Unit,
    private val expectedFlashBytes: Long? = null,
    private val onProgress: (DumpProgress) -> Unit
) {

    enum class Phase { WAIT_BEGIN, RECEIVING, DONE, FAILED, CANCELED }

    data class DumpProgress(
        val phase: Phase,
        val message: String = "",
        val bytesDone: Long = 0,
        val bytesTotal: Long = 0,
        val speedBps: Long = 0
    )

    open class DumpException(message: String) : Exception(message)

    /** ABORT уже получен: прошивка завершает обмен сама, CAN отправлять не нужно. */
    private class FirmwareAbortException(message: String) : DumpException(message)

    data class DumpResult(val totalBytes: Long, val totalCrc32: Long)

    companion object {
        // ---- WDMP v1 (синхронизировано с firmware/read_flash_test/main.c) ----
        private val MAGIC = byteArrayOf(0x57, 0x44, 0x4D, 0x50) // "WDMP"
        private const val VERSION = 1
        private const val TYPE_BEGIN = 0x01
        private const val TYPE_DATA = 0x02
        private const val TYPE_END = 0x03
        private const val TYPE_ABORT = 0x04
        private const val CTRL_ACK = 0x06
        private const val CTRL_NAK = 0x15
        private const val CTRL_CAN = 0x18
        private const val HDR_SIZE = 24
        private const val HDR_CRC_LEN = 18
        private const val MAX_PAYLOAD = 4096
        private const val BEGIN_PAYLOAD = 8
        private const val END_PAYLOAD = 8
        private const val TRIGGER_CMD = "dump\r"

        // ---- таймауты ----
        private const val WAIT_BEGIN_TOTAL_MS = 90_000L   // прошивка может быть ещё в загрузочном тесте
        private const val BYTE_TIMEOUT_MS = 10_000        // за один байт внутри кадра
        private const val NAK_BUDGET = 3                  // повреждённых кадров подряд до отказа
        private const val TAIL_READ_MS = 3000L             // вычитывать лог прошивки после END
    }

    private var reader: ByteSource? = null

    /** HEX-дамп сырых USB-чанков нужен только до BEGIN: в фазе DATA он захламляет монитор и тормозит приём. */
    @Volatile
    private var verboseRx = true

    /** Счётчики принятых по USB чанков/байт для итоговой строки диагностики. */
    private val usbRxChunks = AtomicLong(0)
    private val usbRxBytes = AtomicLong(0)

    /**
     * Все диагностические строки помечаются временем (elapsedRealtime, мс):
     * так лог приложения можно сопоставлять с t=… из трассировки прошивки
     * и видно, когда именно пришёл каждый пакет USB.
     */
    private fun log(line: String) {
        sink("[${SystemClock.elapsedRealtime()} ms] $line")
    }

    // ------------------------------------------------------------------ сценарий

    /**
     * Принять полный дамп Flash в выбранный файл.
     *
     * @param openOutput открывает выходной поток файла (вызывается после
     *        успешного BEGIN-кадра, до отправки ACK по нему).
     * @param deleteOutput удаляет частичный файл при ошибке/отмене.
     * @return итоговые размер и CRC32 принятого образа.
     */
    suspend fun receiveDump(openOutput: () -> OutputStream, deleteOutput: () -> Unit): DumpResult {
        begin()
        var output: OutputStream? = null
        try {
            val rd = reader!!

            // Прошивка после загрузочного теста ждёт команду dump
            val trigger = TRIGGER_CMD.toByteArray(Charsets.US_ASCII)
            log("WDMP TX COMMAND: ${trigger.size} bytes HEX=" + trigger.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) })
            conn.write(trigger)
            log("WDMP TX COMMAND: SerialConnection.write завершён")
            onProgress(DumpProgress(Phase.WAIT_BEGIN, "Ожидание начала передачи…"))
            log("Отправлен триггер dump; жду BEGIN-кадр (до ${WAIT_BEGIN_TOTAL_MS / 1000} с — прошивка может ещё быть в загрузочном тесте)")

            // ---- фаза 1: ожидание BEGIN --------------------------------------
            val begin = waitBegin(rd)

            // Файл открываем ДО отправки ACK по BEGIN: пока ACK не отправлен,
            // прошивка DATA не шлёт, и пауза на открытие SAF-файла не
            // оставляет мост без читающего запроса (в синхронном режиме это
            // окно потери байтов; в асинхронном — просто аккуратность).
            output = openOutput()
            sendCtrl(CTRL_ACK)
            verboseRx = false   // дальше бинарный поток — HEX-дамп чанков не нужен

            val crc = CRC32()
            var received = 0L
            val total = begin.first
            val blockSize = begin.second
            var expectedSeq = 1L   // BEGIN — кадр 0, DATA идут с 1
            var naksInRow = 0

            onProgress(DumpProgress(Phase.RECEIVING, "Приём…", 0, total))
            log("BEGIN: всего $total байт, блоки по $blockSize")

            val start = SystemClock.elapsedRealtime()
            var lastEmit = 0L

            // ---- фаза 2: кадры DATA до END ---------------------------------
            while (true) {
                currentCoroutineContext().ensureActive()

                val frame = readFrameOrNull(rd) ?: run {
                    // повреждённый кадр (CRC16/CRC32): просим повтор
                    sendCtrl(CTRL_NAK)
                    naksInRow++
                    if (naksInRow >= NAK_BUDGET) {
                        throw DumpException(
                            "Канал нестабилен: $NAK_BUDGET повреждённых кадра подряд"
                        )
                    }
                    continue
                }

                when (frame.type) {
                    TYPE_DATA -> {
                        if (frame.seq == expectedSeq) {
                            if (frame.addr != received) {
                                throw DumpException(
                                    "Нарушение порядка блоков: получен адрес ${frame.addr}, ожидался $received"
                                )
                            }
                            val expectedLength = minOf(blockSize.toLong(), total - received).toInt()
                            if (frame.payload.size != expectedLength) {
                                throw DumpException(
                                    "Неверная длина блока: получено ${frame.payload.size}, ожидалось $expectedLength"
                                )
                            }
                            try {
                                output.write(frame.payload)
                            } catch (e: IOException) {
                                throw DumpException("Ошибка записи файла: ${e.message}")
                            }
                            crc.update(frame.payload)
                            received += frame.payload.size
                            expectedSeq++
                            naksInRow = 0
                            sendCtrl(CTRL_ACK)

                            val now = SystemClock.elapsedRealtime()
                            if (now - lastEmit >= 250) {
                                lastEmit = now
                                val speed = if (received > 0) received * 1000 / (now - start) else 0
                                onProgress(
                                    DumpProgress(Phase.RECEIVING, "Приём…", received, total, speed)
                                )
                            }
                        } else if (frame.seq == expectedSeq - 1L) {
                            // повтор уже принятого кадра: подтверждаем, ничего не пишем
                            log("Повторный кадр seq=${frame.seq} — ACK без записи")
                            sendCtrl(CTRL_ACK)
                        } else {
                            throw DumpException(
                                "Пропуск кадров: получен seq=${frame.seq}, ожидался $expectedSeq"
                            )
                        }
                    }

                    TYPE_END -> {
                        if (frame.seq != expectedSeq) {
                            throw DumpException("Неверный seq END-кадра: ${frame.seq}, ожидался $expectedSeq")
                        }
                        if (frame.payload.size != END_PAYLOAD) {
                            throw DumpException("Неверная длина END-кадра")
                        }
                        val totalEnd = le32(frame.payload, 0)
                        val totalCrc = le32(frame.payload, 4)
                        if (received != total || totalEnd != total || received != totalEnd) {
                            throw DumpException(
                                "Размер не совпал: принято $received байт, BEGIN=$total, END=$totalEnd"
                            )
                        }
                        if (frame.addr != total) {
                            throw DumpException("Неверный адрес END-кадра: ${frame.addr}, ожидался $total")
                        }
                        if (crc.value != totalCrc) {
                            throw DumpException(
                                "Общая CRC32 не совпала: получено 0x%08X, заявлено 0x%08X"
                                    .format(crc.value, totalCrc)
                            )
                        }
                        try {
                            output.flush()
                            output.close()
                        } catch (e: IOException) {
                            throw DumpException("Не удалось завершить запись файла: ${e.message}")
                        }
                        sendCtrl(CTRL_ACK)
                        log("Дамп принят целиком: $totalEnd байт, CRC32 0x%08X".format(totalCrc))
                        log("USB RX всего: ${usbRxChunks.get()} чанков, ${usbRxBytes.get()} байт")
                        drainFirmwareTail(rd)
                        onProgress(
                            DumpProgress(
                                Phase.DONE,
                                "Готово: $totalEnd байт, CRC32 0x%08X — совпала".format(totalCrc),
                                received, totalEnd
                            )
                        )
                        return DumpResult(totalEnd, totalCrc)
                    }

                    TYPE_ABORT -> {
                        log("WDMP ABORT получен во время передачи; считываю завершающий лог прошивки")
                        drainFirmwareTail(rd)
                        throw FirmwareAbortException("Прошивка прервала передачу (ABORT)")
                    }

                    TYPE_BEGIN -> {
                        // Повтор BEGIN: прошивка не успела получить первый ACK
                        // и повторила кадр. Новый ACK не шлём — иначе прошивка
                        // примет его за подтверждение первого DATA-кадра и
                        // пропустит блок.
                        log("Повторный BEGIN-кадр seq=${frame.seq} — игнорирую (ACK уже был отправлен)")
                    }

                    else -> throw DumpException("Неожиданный тип кадра 0x%02X".format(frame.type))
                }
            }
        } catch (e: CancellationException) {
            bestEffortCancel()
            closeAndDelete(output, deleteOutput)
            onProgress(DumpProgress(Phase.CANCELED, "Приём отменён"))
            throw e
        } catch (e: DumpException) {
            log("USB RX всего: ${usbRxChunks.get()} чанков, ${usbRxBytes.get()} байт")
            // После принятого ABORT плата уже завершает обмен и выдаёт
            // диагностическую строку. Не посылаем CAN поверх этого лога.
            if (e !is FirmwareAbortException) bestEffortCancel()
            closeAndDelete(output, deleteOutput)
            onProgress(DumpProgress(Phase.FAILED, e.message ?: "Ошибка приёма"))
            throw e
        } catch (e: IOException) {
            bestEffortCancel()
            closeAndDelete(output, deleteOutput)
            onProgress(DumpProgress(Phase.FAILED, "Ошибка ввода-вывода: ${e.message}"))
            throw DumpException("Ошибка ввода-вывода: ${e.message}")
        } catch (e: Exception) {
            bestEffortCancel()
            closeAndDelete(output, deleteOutput)
            onProgress(DumpProgress(Phase.FAILED, e.message ?: "Ошибка приёма"))
            throw DumpException(e.message ?: "Ошибка приёма")
        } finally {
            finish()
        }
    }

    // ------------------------------------------------------------------ фазы

    private fun begin() {
        val p = conn.port ?: throw DumpException("Порт не подключён")
        conn.pauseReader()

        // Диагностика чанков: счётчики ведутся всегда, HEX — только до
        // BEGIN (в фазе DATA построчный HEX захламлял монитор и тормозил приём).
        val onChunk: (ByteArray, Int) -> Unit = { bytes, count ->
            usbRxChunks.incrementAndGet()
            usbRxBytes.addAndGet(count.toLong())
            if (verboseRx) {
                val shown = minOf(count, 48)
                val hex = bytes.take(shown).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                val suffix = if (count > shown) " ... (+${count - shown} bytes)" else ""
                log("WDMP USB RX: $count bytes HEX=$hex$suffix")
            }
        }

        // Приоритет — асинхронному читателю: запросы UsbRequest стоят в
        // очереди ядра непрерывно, и поток DATA-кадров не зависит от пауз
        // приложения. Для Android до 13 и мостов без bulk-IN endpoint'а —
        // синхронное чтение, но тоже непрерывное: PortReader в режиме
        // threaded держит собственный поток чтения и очередь чанков.
        reader = conn.openAsyncReader(onChunk) ?: PortReader(p, onChunk, threaded = true)
        log(
            "WDMP: приём через ${
                if (reader is AsyncSerialReader) "асинхронный USB-читатель"
                else "синхронный PortReader (непрерывное чтение в отдельном потоке)"
            }"
        )
    }

    private fun finish() {
        // ВАЖНО: в отличие от FlashEngine, RTS/DTR не трогаем — сброс платы
        // во время приёма не нужен и вреден.
        // Асинхронный читатель закрываем ДО возврата порта монитору: пока его
        // запросы стоят в очереди ядра, синхронный read() монитора обращался
        // бы к тому же endpoint'у.
        reader?.close()
        reader = null
        conn.resumeReader()
    }

    /** Ожидание BEGIN-кадра; шум до него отбрасывается. Возвращает (total, blockSize). */
    private suspend fun waitBegin(rd: ByteSource): Pair<Long, Int> {
        val deadline = SystemClock.elapsedRealtime() + WAIT_BEGIN_TOTAL_MS
        while (true) {
            currentCoroutineContext().ensureActive()
            val frame = try {
                readFrameOrNull(rd, beginDeadline = deadline)
            } catch (e: DumpException) {
                if (e.message != "таймаут ожидания BEGIN") throw e
                throw DumpException(
                    "Прошивка не начала передачу за ${WAIT_BEGIN_TOTAL_MS / 1000} с. " +
                        "Убедитесь, что на плате тестовая прошивка read_flash_test " +
                        "(после загрузочного теста она пишет «Ready. Send 'dump'…»)."
                )
            }
            if (frame == null) {
                // BEGIN уже целиком прочитан, но CRC32 payload не совпала.
                // NAK безопасен: следующий кадр будет повтором BEGIN.
                log("WDMP BEGIN: CRC32 payload НЕ совпала; отправляю NAK (0x15)")
                sendCtrl(CTRL_NAK)
                continue
            }
            if (frame.type == TYPE_BEGIN && frame.payload.size == BEGIN_PAYLOAD) {
                if (frame.seq != 0L || frame.addr != 0L) {
                    throw DumpException("Некорректный заголовок BEGIN-кадра")
                }
                val total = le32(frame.payload, 0)
                val block = le16(frame.payload, 4)
                if (total <= 0 || total > 16L * 1024 * 1024) {
                    throw DumpException("Недопустимый размер дампа: $total байт")
                }
                if (expectedFlashBytes != null && total != expectedFlashBytes) {
                    throw DumpException(
                        "Объём Flash не совпадает с выбранной платой: получено $total, " +
                            "ожидалось $expectedFlashBytes байт"
                    )
                }
                if (block <= 0 || block > MAX_PAYLOAD || block.toLong() > total) {
                    throw DumpException("Недопустимый размер блока: $block")
                }

                log("WDMP BEGIN принят: seq=${frame.seq}, addr=${frame.addr}, total=$total, block=$block")
                // ACK по BEGIN отправляет вызывающий код (receiveDump):
                // сначала он открывает файл приёма и лишь потом разрешает
                // прошивке слать DATA — иначе между ACK и первым DATA-кадром
                // возникает пауза, в которой мост теряет поток.
                return Pair(total, block)
            }
            // После команды dump первым кадром обязан быть BEGIN.
            log("WDMP: вместо BEGIN получен кадр type=0x%02X seq=%d addr=%d payload=%d"
                .format(frame.type, frame.seq, frame.addr, frame.payload.size))
            if (frame.type == TYPE_ABORT) {
                log("WDMP ABORT: плата прервала передачу до BEGIN; считываю диагностику")
                drainFirmwareTail(rd)
                throw FirmwareAbortException("Плата прервала передачу до BEGIN (ABORT)")
            }
            throw DumpException("Вместо BEGIN получен кадр типа 0x%02X".format(frame.type))
        }
    }

    /**
     * Прочитать один кадр WDMP. Возвращает null только при ошибке CRC32
     * payload — кадр целиком прочитан, поэтому вызывающий может безопасно
     * отправить NAK. Ошибка CRC16 заголовка фатальна: длине payload доверять
     * нельзя, а значит безопасно восстановить границу следующего кадра нельзя.
     */
    private suspend fun readFrameOrNull(rd: ByteSource, beginDeadline: Long = 0L): Frame? {
        // 1) ищем магию «WDMP», шум пропускаем
        var matched = 0
        var idleReads = 0
        val scanDeadline = if (beginDeadline > 0) beginDeadline
            else SystemClock.elapsedRealtime() + BYTE_TIMEOUT_MS
        while (matched < MAGIC.size) {
            currentCoroutineContext().ensureActive()
            val remaining = scanDeadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                if (beginDeadline > 0) throw DumpException("таймаут ожидания BEGIN")
                throw DumpException("Таймаут приёма данных (нет байтов ${BYTE_TIMEOUT_MS / 1000} с)")
            }
            val b = rd.readByte(minOf(500L, remaining).toInt())
            if (b < 0) {
                if (beginDeadline > 0) {
                    // «Сердцебиение»: доказательство, что цикл чтения жив,
                    // даже если ни одного байта не приходит.
                    idleReads++
                    if (idleReads % 10 == 0) {
                        log("WDMP: ожидание BEGIN — $idleReads пустых чтений по 500 мс")
                    }
                }
                continue
            }
            matched = if (b == (MAGIC[matched].toInt() and 0xFF)) matched + 1
            else if (b == (MAGIC[0].toInt() and 0xFF)) 1 else 0
        }

        log("WDMP: найден маркер WDMP; читаю оставшиеся 20 байт заголовка")
        // 2) остаток заголовка (20 байт) + полезная нагрузка
        val rem = ByteArray(20)
        readFill(rd, rem)

        // CRC16 заголовка проверяем ДО использования длины payload.
        // При повреждённом заголовке длина недостоверна: безопасно найти
        // следующий кадр без потери синхронизации невозможно, поэтому
        // завершаем приём и удаляем неполный файл.
        val type = rem[1].toInt() and 0xFF
        val len = le16(rem, 12)

        // CRC16 заголовка: байты кадра 0..17 = магия + rem[0..13]
        val crcInput = ByteArray(HDR_CRC_LEN)
        System.arraycopy(MAGIC, 0, crcInput, 0, 4)
        System.arraycopy(rem, 0, crcInput, 4, 14)
        // rem = байты кадра 4..23: ver(0) type(1) flags(2..3) seq(4..7)
        // addr(8..11) len(12..13) hdr_crc16(14..15) payload_crc32(16..19)
        val actualHeaderCrc = crc16(crcInput)
        val expectedHeaderCrc = le16(rem, 14)

        // Диагностика: точная последовательность всех 24 байт заголовка до проверки CRC.
        val rawHeader = ByteArray(HDR_SIZE)
        System.arraycopy(MAGIC, 0, rawHeader, 0, MAGIC.size)
        System.arraycopy(rem, 0, rawHeader, MAGIC.size, rem.size)
        val headerHex = rawHeader.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        log("WDMP raw header [24]: $headerHex")
        log("WDMP raw header CRC bytes: %02X %02X; computed=0x%04X".format(
            rem[14].toInt() and 0xFF, rem[15].toInt() and 0xFF, actualHeaderCrc
        ))

        if (actualHeaderCrc != expectedHeaderCrc) {
            log("WDMP: CRC16 заголовка НЕ совпала: вычислено=0x%04X, принято=0x%04X"
                .format(actualHeaderCrc, expectedHeaderCrc))
            throw DumpException("Повреждён заголовок WDMP (CRC16): безопасная синхронизация невозможна")
        }

        val version = rem[0].toInt() and 0xFF
        val seq = le32(rem, 4)
        val addr = le32(rem, 8)
        log("WDMP header OK: ver=$version type=0x%02X seq=$seq addr=$addr len=$len hdrCRC=0x%04X"
            .format(type, actualHeaderCrc))
        if (version != VERSION) {
            throw DumpException("Неподдерживаемая версия протокола: $version")
        }
        if (len > MAX_PAYLOAD) {
            throw DumpException("Недопустимая длина кадра: $len")
        }

        val payload = ByteArray(len)
        if (len > 0) readFill(rd, payload)

        val crc = CRC32()
        crc.update(payload)
        val expectedPayloadCrc = le32(rem, 16)
        if (crc.value != expectedPayloadCrc) {
            log("WDMP payload CRC32 НЕ совпала: type=0x%02X seq=$seq len=$len вычислено=0x%08X принято=0x%08X"
                .format(type, len, crc.value, expectedPayloadCrc))
            return null    // повреждён блок
        }

        log("WDMP frame OK: type=0x%02X seq=$seq addr=$addr payload=$len CRC32=0x%08X"
            .format(type, crc.value))
        return Frame(type, seq, addr, payload)
    }

    /** Дочитать байты после END: лог прошивки о завершении дампа. */
    private suspend fun drainFirmwareTail(rd: ByteSource) {
        // Читаем сразу, без слепой задержки: буфер USB-приёма без
        // выставленного запроса вмещает всего ~230 байт, и любая пауза
        // гарантированно теряет начало диагностического вывода прошивки.
        val sb = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + TAIL_READ_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val b = rd.readByte(50)
            if (b < 0) continue
            val ch = b.toChar()
            if (ch == '\n' || ch == '\r' || ch == '\t' || ch in ' ' .. '~' || ch.code >= 0xA0) {
                sb.append(ch)
            }
        }
        val text = sb.toString().trim()
        if (text.isNotEmpty()) log(text)
    }

    // ------------------------------------------------------------------ утилиты

    private class Frame(
        val type: Int,
        val seq: Long,
        val addr: Long,
        val payload: ByteArray
    )

    private suspend fun readFill(rd: ByteSource, buf: ByteArray) {
        var pos = 0
        val deadline = SystemClock.elapsedRealtime() + BYTE_TIMEOUT_MS
        while (pos < buf.size) {
            currentCoroutineContext().ensureActive()
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                throw DumpException("Таймаут приёма данных в середине кадра")
            }
            val b = rd.readByte(minOf(500L, remaining).toInt())
            if (b < 0) continue
            buf[pos++] = b.toByte()
        }
    }

    private fun sendCtrl(byte: Int) {
        val name = when (byte) {
            CTRL_ACK -> "ACK"
            CTRL_NAK -> "NAK"
            CTRL_CAN -> "CAN"
            else -> "control 0x%02X".format(byte)
        }
        try {
            log("WDMP USB TX: подготовлен $name, HEX=%02X".format(byte))
            log("WDMP CTRL TX: вызов SerialConnection.write для $name (0x%02X)".format(byte))
            conn.write(byteArrayOf(byte.toByte()), 200)
            log("WDMP CTRL TX: SerialConnection.write вернулся без исключения для $name (0x%02X)".format(byte))
        } catch (e: Exception) {
            log("WDMP CTRL TX ERROR: $name (0x%02X): ${e.message}".format(byte))
            throw DumpException("Не удалось отправить $name в плату: ${e.message}")
        }
    }

    private fun bestEffortCancel() {
        // Ошибка отправки CAN не должна скрывать исходную причину сбоя.
        try {
            sendCtrl(CTRL_CAN)
        } catch (_: Exception) {
        }
    }

    private fun closeAndDelete(output: OutputStream?, deleteOutput: () -> Unit) {
        try {
            output?.close()
        } catch (_: Exception) {
        }
        try {
            deleteOutput()
        } catch (_: Exception) {
        }
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 3 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    /** CRC16-CCITT/FALSE (poly 0x1021, init 0xFFFF) — как в прошивке. */
    private fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }
}
