package dev.w801.flasher.serial

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Диагностический захват сырого потока с USB-UART моста (CH34x и аналоги).
 *
 * Цель — увидеть, что реально приходит от bulk-IN, без парсера WDMP:
 * размеры чанков, паузы между ними, общая скорость и полнота потока.
 * Использует тот же путь чтения, что и DumpEngine:
 *  - AsyncSerialReader (Android 13+, очередь UsbRequest в ядре),
 *  - иначе PortReader(threaded = true).
 *
 * Пока захват идёт, монитор порта приостановлен. Каждый USB-чанк
 * пишется в OutputStream и учитывается в статистике. По окончании
 * (таймаут тишины, отмена или ошибка) в sink выводится отчёт.
 */
class UsbRxCapture(
    private val conn: SerialConnection,
    private val sink: (String) -> Unit,
    private val onProgress: (CaptureProgress) -> Unit
) {

    data class CaptureProgress(
        val phase: Phase,
        val message: String = "",
        val bytesDone: Long = 0,
        val chunks: Long = 0,
        val speedBps: Long = 0
    )

    enum class Phase { RUNNING, DONE, FAILED, CANCELED }

    class CaptureException(message: String) : Exception(message)

    companion object {
        /** Сколько ждать первого байта после старта (мс). */
        private const val FIRST_BYTE_TIMEOUT_MS = 15_000

        /** Тишина после последнего чанка, после которой захват завершается. */
        private const val IDLE_STOP_MS = 3_000

        /** Период обновления прогресса в UI. */
        private const val PROGRESS_INTERVAL_MS = 250L

        /** Сколько первых байт чанка показывать в HEX-логе. */
        private const val HEX_PREVIEW = 32

        /** Максимум строк HEX в лог (чтобы не забить буфер при длинном потоке). */
        private const val MAX_HEX_LOG_LINES = 80
    }

    private var reader: ByteSource? = null
    private val usbChunks = AtomicLong(0)
    private val usbBytes = AtomicLong(0)

    // Статистика чанков: размер → количество
    private val sizeHist = HashMap<Int, Long>()
    // Пробелы между чанками (мс) для max/avg
    private var gapCount = 0L
    private var gapSumMs = 0L
    private var gapMaxMs = 0L
    private var lastChunkAt = 0L
    private var firstChunkAt = 0L
    private var hexLinesLogged = 0
    private var readerLabel = "unknown"

    private fun log(line: String) {
        sink("[${SystemClock.elapsedRealtime()} ms] $line")
    }

    /**
     * Захватить сырой RX в [openOutput] до тишины [IDLE_STOP_MS] или отмены.
     *
     * @param sendDumpTrigger если true — сразу после старта читателя отправить
     *        ASCII-команду `dump\r`, чтобы прошивка read_flash_test начала
     *        WDMP-поток. Для произвольного трафика оставить false.
     */
    suspend fun capture(
        openOutput: () -> OutputStream,
        deleteOutput: () -> Unit,
        sendDumpTrigger: Boolean = true
    ): Long {
        begin()
        var output: OutputStream? = null
        try {
            output = openOutput()
            if (sendDumpTrigger) {
                val trigger = "dump\r".toByteArray(Charsets.US_ASCII)
                log("TX trigger: ${trigger.size} bytes HEX=" +
                    trigger.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) })
                conn.write(trigger)
            } else {
                log("TX trigger: не отправляется (сырой захват без dump)")
            }

            onProgress(CaptureProgress(Phase.RUNNING, "Ожидание данных…"))
            log("Читатель: $readerLabel — жду первый чанк (до ${FIRST_BYTE_TIMEOUT_MS / 1000} с)")

            val start = SystemClock.elapsedRealtime()
            var lastEmit = 0L
            var lastDataAt = start
            var gotAny = false

            // Читаем байты через ByteSource, но собираем их обратно в
            // «логические» чанки по callback onChunk — там же статистика.
            // Здесь только ждём данные и пишем уже накопленное в файл
            // через onChunk; цикл нужен, чтобы coroutine могла отмениться
            // и чтобы сработал idle-stop.
            val rd = reader!!
            while (true) {
                currentCoroutineContext().ensureActive()
                val b = rd.readByte(200)
                val now = SystemClock.elapsedRealtime()
                if (b >= 0) {
                    // Байт уже учтён в onChunk (файл + статистика).
                    // readByte лишь «съедает» очередь, чтобы она не росла.
                    gotAny = true
                    lastDataAt = now
                } else {
                    if (!gotAny && now - start >= FIRST_BYTE_TIMEOUT_MS) {
                        throw CaptureException(
                            "Нет данных от порта за ${FIRST_BYTE_TIMEOUT_MS / 1000} с " +
                                "(проверьте, что прошивка в режиме Ready и отправлена команда dump)"
                        )
                    }
                    if (gotAny && now - lastDataAt >= IDLE_STOP_MS) {
                        log("Тишина ${IDLE_STOP_MS} мс после последнего чанка — завершаю захват")
                        break
                    }
                }

                if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
                    lastEmit = now
                    val done = usbBytes.get()
                    val elapsed = (now - start).coerceAtLeast(1)
                    val speed = if (done > 0) done * 1000 / elapsed else 0
                    onProgress(
                        CaptureProgress(
                            Phase.RUNNING,
                            "Захват…",
                            bytesDone = done,
                            chunks = usbChunks.get(),
                            speedBps = speed
                        )
                    )
                }
            }

            try {
                output.flush()
                output.close()
                output = null
            } catch (e: IOException) {
                throw CaptureException("Ошибка записи файла: ${e.message}")
            }

            val total = usbBytes.get()
            val report = buildReport(total)
            log(report)
            onProgress(
                CaptureProgress(
                    Phase.DONE,
                    "Захват завершён: $total байт, ${usbChunks.get()} чанков",
                    bytesDone = total,
                    chunks = usbChunks.get()
                )
            )
            return total
        } catch (e: CancellationException) {
            closeAndDelete(output, deleteOutput)
            onProgress(CaptureProgress(Phase.CANCELED, "Захват отменён"))
            throw e
        } catch (e: CaptureException) {
            closeAndDelete(output, deleteOutput)
            onProgress(CaptureProgress(Phase.FAILED, e.message ?: "Ошибка захвата"))
            throw e
        } catch (e: Exception) {
            closeAndDelete(output, deleteOutput)
            onProgress(CaptureProgress(Phase.FAILED, e.message ?: "Ошибка захвата"))
            throw CaptureException(e.message ?: "Ошибка захвата")
        } finally {
            finish()
        }
    }

    private fun begin() {
        val p = conn.port ?: throw CaptureException("Порт не подключён")
        conn.pauseReader()

        val onChunk: (ByteArray, Int) -> Unit = { bytes, count ->
            if (count <= 0) return@let
            val now = SystemClock.elapsedRealtime()
            val n = usbChunks.incrementAndGet()
            usbBytes.addAndGet(count.toLong())

            // gaps
            if (lastChunkAt > 0L) {
                val gap = now - lastChunkAt
                gapCount++
                gapSumMs += gap
                if (gap > gapMaxMs) gapMaxMs = gap
            } else {
                firstChunkAt = now
            }
            lastChunkAt = now

            // histogram
            sizeHist[count] = (sizeHist[count] ?: 0L) + 1L

            // limited HEX log of early chunks (useful to see BEGIN magic)
            if (hexLinesLogged < MAX_HEX_LOG_LINES) {
                hexLinesLogged++
                val shown = minOf(count, HEX_PREVIEW)
                val hex = bytes.take(shown).joinToString(" ") {
                    "%02X".format(it.toInt() and 0xFF)
                }
                val more = if (count > shown) " ... (+${count - shown})" else ""
                log("USB RX #$n: $count bytes HEX=$hex$more")
            }

            // write to file — must not throw into reader thread
            try {
                // file write happens from the consumer side via a side channel;
                // here we only record; actual write is done in the suspend loop
                // by draining… but we need the bytes. Store last chunk for write.
                // Simpler: write from onChunk under lock into the current output.
                // Output is set after begin(); use a holder.
                outputHolder?.write(bytes, 0, count)
            } catch (_: Exception) {
                // will surface on next progress / idle
            }
        }

        val async = conn.openAsyncReader(onChunk)
        if (async != null) {
            reader = async
            readerLabel = "AsyncSerialReader (UsbRequest queue)"
        } else {
            reader = PortReader(p, onChunk, threaded = true)
            readerLabel = "PortReader(threaded)"
        }
        log("USB RX capture started, reader=$readerLabel")
    }

    /** OutputStream, доступный callback'у onChunk (один захват — один поток записи). */
    @Volatile
    private var outputHolder: OutputStream? = null

    private fun finish() {
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        reader = null
        outputHolder = null
        try {
            conn.resumeReader()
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

    private fun buildReport(total: Long): String {
        val sb = StringBuilder()
        sb.appendLine("=== USB RX CAPTURE REPORT ===")
        sb.appendLine("reader: $readerLabel")
        sb.appendLine("total bytes: $total")
        sb.appendLine("total chunks: ${usbChunks.get()}")
        if (firstChunkAt > 0L && lastChunkAt > firstChunkAt) {
            val wall = lastChunkAt - firstChunkAt
            val rate = if (wall > 0) total * 1000 / wall else 0
            sb.appendLine("wall time (first→last chunk): ${wall} ms")
            sb.appendLine("avg rate: $rate B/s (~${rate * 10 / 1152} % of 115200 baud payload)")
        }
        if (gapCount > 0) {
            sb.appendLine(
                "inter-chunk gaps: count=$gapCount, max=${gapMaxMs} ms, " +
                    "avg=${gapSumMs / gapCount} ms"
            )
        }
        sb.appendLine("chunk size histogram (size → count):")
        val sizes = sizeHist.keys.sorted()
        for (s in sizes) {
            sb.appendLine("  $s → ${sizeHist[s]}")
        }
        // quick WDMP BEGIN check
        sb.appendLine("(см. первые HEX-строки выше: magic WDMP = 57 44 4D 50)")
        return sb.toString().trimEnd()
    }

    // Переопределяем openOutput path so onChunk can write.
    // capture() sets outputHolder after openOutput().
    suspend fun captureWithHolder(
        openOutput: () -> OutputStream,
        deleteOutput: () -> Unit,
        sendDumpTrigger: Boolean = true
    ): Long {
        begin()
        var output: OutputStream? = null
        try {
            output = openOutput()
            outputHolder = output
            if (sendDumpTrigger) {
                val trigger = "dump\r".toByteArray(Charsets.US_ASCII)
                log("TX trigger: ${trigger.size} bytes HEX=" +
                    trigger.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) })
                conn.write(trigger)
            } else {
                log("TX trigger: не отправляется")
            }
            onProgress(CaptureProgress(Phase.RUNNING, "Ожидание данных…"))
            log("Читатель: $readerLabel — жду первый чанк (до ${FIRST_BYTE_TIMEOUT_MS / 1000} с)")

            val start = SystemClock.elapsedRealtime()
            var lastEmit = 0L
            var lastDataAt = start
            var gotAny = false
            val rd = reader!!

            while (true) {
                currentCoroutineContext().ensureActive()
                val b = rd.readByte(200)
                val now = SystemClock.elapsedRealtime()
                if (b >= 0) {
                    gotAny = true
                    lastDataAt = now
                } else {
                    if (!gotAny && now - start >= FIRST_BYTE_TIMEOUT_MS) {
                        throw CaptureException(
                            "Нет данных от порта за ${FIRST_BYTE_TIMEOUT_MS / 1000} с " +
                                "(проверьте прошивку read_flash_test и готовность к dump)"
                        )
                    }
                    if (gotAny && now - lastDataAt >= IDLE_STOP_MS) {
                        log("Тишина ${IDLE_STOP_MS} мс — завершаю захват")
                        break
                    }
                }
                if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
                    lastEmit = now
                    val done = usbBytes.get()
                    val elapsed = (now - start).coerceAtLeast(1)
                    val speed = if (done > 0) done * 1000 / elapsed else 0
                    onProgress(
                        CaptureProgress(
                            Phase.RUNNING, "Захват…",
                            bytesDone = done, chunks = usbChunks.get(), speedBps = speed
                        )
                    )
                }
            }

            try {
                output.flush()
                output.close()
                output = null
                outputHolder = null
            } catch (e: IOException) {
                throw CaptureException("Ошибка записи файла: ${e.message}")
            }

            val total = usbBytes.get()
            log(buildReport(total))
            onProgress(
                CaptureProgress(
                    Phase.DONE,
                    "Захват завершён: $total байт, ${usbChunks.get()} чанков",
                    bytesDone = total, chunks = usbChunks.get()
                )
            )
            return total
        } catch (e: CancellationException) {
            outputHolder = null
            closeAndDelete(output, deleteOutput)
            onProgress(CaptureProgress(Phase.CANCELED, "Захват отменён"))
            throw e
        } catch (e: CaptureException) {
            outputHolder = null
            closeAndDelete(output, deleteOutput)
            onProgress(CaptureProgress(Phase.FAILED, e.message ?: "Ошибка захвата"))
            throw e
        } catch (e: Exception) {
            outputHolder = null
            closeAndDelete(output, deleteOutput)
            onProgress(CaptureProgress(Phase.FAILED, e.message ?: "Ошибка захвата"))
            throw CaptureException(e.message ?: "Ошибка захвата")
        } finally {
            finish()
        }
    }
}
