package dev.w801.flasher.serial

import android.content.Context
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * First Android-side LNK1 runner.
 *
 * It takes exclusive ownership of the shared USB-UART operation slot, pauses
 * the monitor reader, resets the board so HELLO cannot be missed, and runs the
 * conservative 115200/16-byte/20-ms/10-s profile. The class is intentionally
 * UI-independent so a ForegroundService can own it in the next integration step.
 *
 * IMPORTANT: this class alone is not yet a screen-off/background implementation.
 */
class UartLinkTestEngine(context: Context) {
    interface Listener {
        fun onProgress(progress: Progress)
        fun onFinished(result: Result)
    }

    data class Progress(
        val phase: String,
        val elapsedMs: Long,
        val bytesReceived: Long,
        val payloadBytesReceived: Long,
        val payloadBytesPerSecond: Long,
        val validFrames: Long,
        val crcErrors: Long,
        val missingFrames: Long,
        val duplicateFrames: Long,
        val lastSequence: Long,
        val message: String
    )

    data class Result(
        val success: Boolean,
        val canceled: Boolean,
        val message: String,
        val testId: Long,
        val durationMs: Long,
        val bytesReceived: Long,
        val payloadBytesReceived: Long,
        val payloadBytesPerSecond: Long,
        val validFrames: Long,
        val crcErrors: Long,
        val missingFrames: Long,
        val duplicateFrames: Long,
        val retries: Long,
        val boardCounters: UartLinkProtocol.Counters?,
        val report: String
    )

    private val manager = SerialConnectionManager.get(context.applicationContext)
    private val serial = manager.serial
    private val cancelRequested = AtomicBoolean(false)
    private val rawCapture = RawCapture()
    @Volatile private var worker: Thread? = null
    @Volatile private var listener: Listener? = null

    fun start(listener: Listener): Boolean {
        if (worker?.isAlive == true) return false
        if (!manager.tryAcquireOperation(OPERATION)) return false
        if (serial.port == null) {
            manager.releaseOperation(OPERATION)
            return false
        }
        this.listener = listener
        cancelRequested.set(false)
        rawCapture.reset()
        worker = thread(name = "w80x-uart-link-test", priority = Thread.NORM_PRIORITY + 1) {
            execute()
        }
        return true
    }

    fun stop() {
        cancelRequested.set(true)
    }

    private fun execute() {
        val began = System.currentTimeMillis()
        val testId = (System.nanoTime() and 0xFFFFFFFFL).let { if (it == 0L) 1L else it }
        val originalBaud = serial.currentBaud
        val parser = UartLinkProtocol.Parser()
        val frames = ArrayDeque<UartLinkProtocol.Frame>()
        var reader: PortReader? = null
        var success = false
        var canceled = false
        var message = "Тест не завершён"
        var bytesReceived = 0L
        var payloadBytesReceived = 0L
        var firstDataAtMs = 0L
        var validFrames = 0L
        var missing = 0L
        var duplicates = 0L
        var lastSequence = 0L
        var retries = 0L
        var boardCounters: UartLinkProtocol.Counters? = null
        var resultSeen = false
        val events = StringBuilder()
        fun log(line: String) {
            if (events.length < MAX_EVENT_CHARS) {
                val epochMs = System.currentTimeMillis()
                val elapsedMs = epochMs - began
                events.append("EVENT epoch_ms=").append(epochMs)
                    .append(" elapsed_ms=").append(elapsedMs)
                    .append(' ').append(line).append('\n')
            }
        }
        fun appendFinal(line: String) {
            val remaining = MAX_REPORT_CHARS - events.length
            if (remaining <= 0) return
            events.append(line.take(remaining))
            if (line.length < remaining && !line.endsWith("\n")) events.append('\n')
        }
        fun progress(phase: String, text: String) {
            try {
                listener?.onProgress(
                    Progress(
                        phase, System.currentTimeMillis() - began, bytesReceived,
                        payloadBytesReceived, payloadRate(firstDataAtMs, payloadBytesReceived),
                        validFrames, parser.badHeaders + parser.badPayloads,
                        missing, duplicates, lastSequence, text
                    )
                )
            } catch (_: Exception) {}
        }

        try {
            serial.pauseReader()
            serial.setBaud(115200)
            val port = serial.port ?: throw IOException("USB-UART порт закрыт")
            reader = PortReader(port, threaded = true)

            // Reboot while the dedicated reader is already active; HELLO is not lost.
            serial.setRts(true)
            Thread.sleep(120)
            serial.setRts(false)
            progress("WAIT_HELLO", "Сброс платы, ожидание LNK1 HELLO")
            val hello = awaitFrame(reader, parser, frames, 8_000, began, ::log) { bytesReceived += it }
                ?: throw IOException("Не получен HELLO от платы за 8 секунд")
            if (hello.type != UartLinkProtocol.Type.HELLO || hello.payload.isNotEmpty()) {
                throw IOException("Неожиданный первый кадр: ${hello.type}")
            }
            log("HELLO received; test_id will be 0x${testId.toString(16)}")

            val start = UartLinkProtocol.Frame(
                UartLinkProtocol.Type.START, 0, testId, 0, UartLinkProtocol.startPayload()
            )
            serial.write(UartLinkProtocol.encode(start))
            progress("WAIT_STARTED", "Профиль отправлен, ожидание подтверждения")
            val started = awaitMatching(reader, parser, frames, 3_000, began, testId, ::log) { bytesReceived += it }
            if (started.type != UartLinkProtocol.Type.STARTED ||
                !started.payload.contentEquals(UartLinkProtocol.startPayload())) {
                throw IOException("Плата не подтвердила параметры теста (STARTED)")
            }
            log("STARTED: 115200 baud, payload=16, interval=20ms, duration=10000ms")
            progress("RUNNING", "Приём и проверка данных W801 → Android")

            val deadline = System.currentTimeMillis() + 16_000
            while (!cancelRequested.get() && System.currentTimeMillis() < deadline) {
                val frame = readNext(reader, parser, frames, 250, ::log) { bytesReceived += it } ?: continue
                if (frame.testId != testId) {
                    val detail = "Unexpected test_id=0x${frame.testId.toString(16)}"
                    rawCapture.markFailure(detail)
                    log("IGNORED frame with unexpected test_id=0x${frame.testId.toString(16)}")
                    continue
                }
                when (frame.type) {
                    UartLinkProtocol.Type.DATA -> {
                        val expected = UartLinkProtocol.expectedPattern(testId, frame.sequence, frame.payload.size)
                        val patternOk = frame.payload.contentEquals(expected)
                        val isDuplicate = lastSequence > 0L && frame.sequence <= lastSequence
                        if (!patternOk || frame.payload.size != 16) {
                            rawCapture.markFailure("DATA validation failed seq=${frame.sequence} len=${frame.payload.size} patternOk=$patternOk")
                            serial.write(UartLinkProtocol.encode(UartLinkProtocol.Frame(
                                UartLinkProtocol.Type.NAK, 0, testId, frame.sequence,
                                UartLinkProtocol.sequencePayload(frame.sequence)
                            )))
                            retries++
                            log("NAK seq=${frame.sequence}; patternOk=$patternOk; len=${frame.payload.size}")
                        } else {
                            if (firstDataAtMs == 0L) firstDataAtMs = System.currentTimeMillis()
                            payloadBytesReceived += frame.payload.size
                            if (isDuplicate) {
                                duplicates++
                            } else {
                                if (frame.sequence > lastSequence + 1L) {
                                    val gap = frame.sequence - lastSequence - 1L
                                    missing += gap
                                    log("SEQUENCE_GAP expected=${lastSequence + 1L} received=${frame.sequence} missing=$gap")
                                }
                                lastSequence = frame.sequence
                                validFrames++
                            }
                            serial.write(UartLinkProtocol.encode(UartLinkProtocol.Frame(
                                UartLinkProtocol.Type.ACK, 0, testId, frame.sequence,
                                UartLinkProtocol.sequencePayload(frame.sequence)
                            )))
                        }
                    }
                    UartLinkProtocol.Type.STATUS, UartLinkProtocol.Type.RESULT -> {
                        boardCounters = UartLinkProtocol.decodeCounters(frame.payload)
                        if (frame.type == UartLinkProtocol.Type.RESULT) {
                            resultSeen = true
                            log("RESULT received; boardCountersValid=${boardCounters != null}")
                        }
                    }
                    UartLinkProtocol.Type.ERROR -> {
                        val code = if (frame.payload.size >= 4) UartLinkProtocol.u32(frame.payload, 0) else -1
                        rawCapture.markFailure("Board ERROR code=$code seq=${frame.sequence}")
                        throw IOException("Ошибка платы ERROR code=$code seq=${frame.sequence}")
                    }
                    else -> log("Unexpected frame ${frame.type} seq=${frame.sequence}")
                }
                progress("RUNNING", "Принято кадров: $validFrames; последний sequence: $lastSequence")
                if (resultSeen) break
            }

            canceled = cancelRequested.get()
            if (canceled) {
                try {
                    serial.write(UartLinkProtocol.encode(UartLinkProtocol.Frame(
                        UartLinkProtocol.Type.STOP, 0, testId, 0, byteArrayOf()
                    )))
                } catch (_: Exception) {}
                message = "Тест остановлен пользователем"
            } else if (resultSeen && validFrames > 0 && boardCounters != null &&
                boardCounters.ackedFrames == validFrames && boardCounters.generatedFrames == boardCounters.ackedFrames) {
                success = true
                message = "Тестовый обмен завершён; счётчики Android и платы совпали"
            } else if (resultSeen) {
                throw IOException("RESULT получен, но счётчики Android и платы не совпали: Android=$validFrames, board=$boardCounters")
            } else {
                throw IOException("Не получен итоговый RESULT платы до тайм-аута")
            }
        } catch (e: Exception) {
            canceled = cancelRequested.get()
            message = if (canceled) "Тест остановлен пользователем" else (e.message ?: e.javaClass.simpleName)
            if (!canceled) rawCapture.markFailure(message)
            log("ERROR: $message")
        } finally {
            try { reader?.close() } catch (_: Exception) {}
            try {
                if (serial.port != null && serial.currentBaud != originalBaud) serial.setBaud(originalBaud)
            } catch (_: Exception) {}
            try { serial.resumeReader() } catch (_: Exception) {}
            manager.releaseOperation(OPERATION)
            val elapsed = System.currentTimeMillis() - began
            val crcErrors = parser.badHeaders + parser.badPayloads
            val payloadBytesPerSecond = payloadRate(firstDataAtMs, payloadBytesReceived)
            appendFinal("FINAL success=$success canceled=$canceled elapsed_ms=$elapsed rx_bytes=$bytesReceived payload_bytes=$payloadBytesReceived payload_Bps=$payloadBytesPerSecond frames=$validFrames crc_errors=$crcErrors parser_bad_headers=${parser.badHeaders} parser_bad_payloads=${parser.badPayloads} parser_discarded_bytes=${parser.discardedBytes} missing=$missing duplicates=$duplicates retries=$retries last_seq=$lastSequence\n")
            boardCounters?.let { appendFinal("BOARD counters: $it\n") }
            if (!success && resultSeen && boardCounters == null) appendFinal("RESULT counter payload invalid (expected 36 bytes)\n")
            rawCapture.render().takeIf { it.isNotEmpty() }?.let { appendFinal(it) }
            val result = Result(
                success, canceled, message, testId, elapsed, bytesReceived,
                payloadBytesReceived, payloadBytesPerSecond, validFrames,
                crcErrors, missing, duplicates, retries, boardCounters, events.toString()
            )
            progress(if (success) "DONE" else if (canceled) "CANCELED" else "FAILED", message)
            try { listener?.onFinished(result) } catch (_: Exception) {}
            worker = null
        }
    }

    private fun awaitFrame(
        reader: PortReader,
        parser: UartLinkProtocol.Parser,
        frames: ArrayDeque<UartLinkProtocol.Frame>,
        timeoutMs: Long,
        began: Long,
        log: (String) -> Unit,
        onBytes: (Long) -> Unit
    ): UartLinkProtocol.Frame? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cancelRequested.get() && System.currentTimeMillis() < deadline) {
            readNext(reader, parser, frames, 100, log, onBytes)?.let { return it }
        }
        return null
    }

    private fun awaitMatching(
        reader: PortReader,
        parser: UartLinkProtocol.Parser,
        frames: ArrayDeque<UartLinkProtocol.Frame>,
        timeoutMs: Long,
        began: Long,
        testId: Long,
        log: (String) -> Unit,
        onBytes: (Long) -> Unit
    ): UartLinkProtocol.Frame {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cancelRequested.get() && System.currentTimeMillis() < deadline) {
            val frame = readNext(reader, parser, frames, 100, log, onBytes) ?: continue
            if (frame.testId == testId) return frame
        }
        throw IOException("Тайм-аут ожидания STARTED")
    }

    private fun readNext(
        reader: PortReader,
        parser: UartLinkProtocol.Parser,
        frames: ArrayDeque<UartLinkProtocol.Frame>,
        timeoutMs: Int,
        log: (String) -> Unit,
        onBytes: (Long) -> Unit
    ): UartLinkProtocol.Frame? {
        if (frames.isNotEmpty()) return frames.removeFirst()
        val chunk = reader.readChunk(timeoutMs) ?: return null
        if (chunk.isEmpty()) return null
        rawCapture.append(chunk)
        val badBefore = parser.badHeaders + parser.badPayloads
        val parsed = parser.feed(chunk)
        val badAfter = parser.badHeaders + parser.badPayloads
        if (badAfter > badBefore) {
            val detail = parser.firstFeedErrorDescription
                ?: parser.lastErrorDescription
                ?: "LNK1 parser rejected input without detail"
            rawCapture.markFailure(detail)
            log("PARSER_ERROR $detail bad_headers=${parser.badHeaders} bad_payloads=${parser.badPayloads}")
        }
        onBytes(chunk.size.toLong())
        frames.addAll(parsed)
        return if (frames.isEmpty()) null else frames.removeFirst()
    }

    private fun payloadRate(firstDataAtMs: Long, payloadBytes: Long): Long {
        if (firstDataAtMs <= 0L || payloadBytes <= 0L) return 0L
        val elapsedMs = (System.currentTimeMillis() - firstDataAtMs).coerceAtLeast(1L)
        return payloadBytes * 1000L / elapsedMs
    }

    private class RawCapture(
        private val ringCapacity: Int = 4096,
        private val beforeBytes: Int = 256,
        private val afterBytes: Int = 256
    ) {
        private val ring = java.util.ArrayDeque<Byte>()
        private val snapshot = ArrayList<Byte>(beforeBytes + afterBytes)
        private var failureReason: String? = null
        private var remainingAfter = 0

        @Synchronized
        fun reset() {
            ring.clear()
            snapshot.clear()
            failureReason = null
            remainingAfter = 0
        }

        @Synchronized
        fun append(bytes: ByteArray) {
            for (byte in bytes) {
                ring.addLast(byte)
                if (ring.size > ringCapacity) ring.removeFirst()
                if (failureReason != null && remainingAfter > 0) {
                    snapshot.add(byte)
                    remainingAfter--
                }
            }
        }

        @Synchronized
        fun markFailure(reason: String) {
            if (failureReason != null) return
            failureReason = reason
            val start = (ring.size - beforeBytes).coerceAtLeast(0)
            ring.forEachIndexed { index, byte ->
                if (index >= start) snapshot.add(byte)
            }
            remainingAfter = afterBytes
        }

        @Synchronized
        fun render(): String {
            val reason = failureReason ?: return ""
            val out = StringBuilder()
            out.append("RAW_HEX first_failure=\"")
                .append(reason.replace("\\", "\\\\").replace("\"", "'"))
                .append("\" captured_bytes=").append(snapshot.size).append('\n')
            snapshot.forEachIndexed { index, byte ->
                if (index % 16 == 0) {
                    if (index > 0) out.append('\n')
                    out.append(String.format("%04X: ", index))
                } else {
                    out.append(' ')
                }
                out.append(String.format("%02X", byte.toInt() and 0xFF))
            }
            out.append('\n')
            return out.toString()
        }
    }

    companion object {
        private const val OPERATION = "UART link stress test"
        private const val MAX_EVENT_CHARS = 24 * 1024
        private const val MAX_REPORT_CHARS = 32 * 1024
    }
}
