package dev.w801.flasher.net

import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue

/**
 * Байтовая очередь между фоновым ридером транспорта и движком WWB:
 * транспорт вызывает [push] из своего потока чтения, движок забирает байты
 * через [readByte] с таймаутом (аналог PortReader у USB-пути).
 *
 * В отличие от USB, где движок читает порт сам (reader приостановлен),
 * у беспроводных транспортов фоновое чтение не останавливается: TCP-сокет
 * нельзя «поделиться» между читателями, а BLE отдаёт данные только колбэками.
 * Вместо этого движок подменяет получателя байтов (WirelessTransport.setByteSink).
 */
class ChunkReader {

    private val chunks = ArrayBlockingQueue<ByteArray>(512)

    /** Текущий непрочитанный кусок и позиция в нём. */
    private var current: ByteArray? = null
    private var pos = 0

    /** Добавить порцию байтов (из потока чтения транспорта). */
    fun push(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        // при переполнении очереди стараемся не ронять канал — блокируемся
        // коротко: поток чтения подождёт, движок потребляет быстрее, чем
        // успевает наполниться буфер TCP/BLE
        try {
            chunks.put(chunk)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Прочитать один байт с таймаутом.
     * @return байт (0..255) или -1 по таймауту.
     */
    fun readByte(timeoutMs: Long): Int {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val c = current
            if (c != null && pos < c.size) {
                val b = c[pos].toInt() and 0xFF
                pos++
                if (pos >= c.size) {
                    current = null
                    pos = 0
                }
                return b
            }
            val now = SystemClock.elapsedRealtime()
            if (now >= deadline) return -1
            val next = chunks.poll(deadline - now, java.util.concurrent.TimeUnit.MILLISECONDS)
                ?: return -1
            current = next
            pos = 0
        }
    }

    /** Отбросить всё накопленное (мусор до кадра и остатки прошлых сессий). */
    fun drain() {
        chunks.clear()
        current = null
        pos = 0
    }
}
