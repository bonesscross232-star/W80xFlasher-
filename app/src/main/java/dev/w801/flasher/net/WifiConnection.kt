package dev.w801.flasher.net

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Wi-Fi-транспорт: TCP-клиент к беспроводному мосту на плате W80x
 * (прошивка firmware/w80x_wireless_bridge, протокол — docs/wwb-protocol.md).
 *
 * Модель повторяет SerialConnection:
 *  - фоновый поток чтения всегда активен и отдаёт байты в [Listener.onSerialData]
 *    (монитор) либо в byteSink (движок WWB на время прошивки);
 *  - write() синхронный, потокобезопасный — выполняется в потоке вызывающего;
 *  - состояния единые ([ConnState]): Connecting → Connected → Disconnected.
 *
 * В отличие от USB у TCP нет RTS/DTR и смены скорости — сброс платы и
 * повторный вход в загрузчик выполняются командой REBOOT протокола WWB.
 */
class WifiConnection : WirelessTransport {

    interface Listener {
        /** Новые данные из канала (вызывается из фонового потока, только пока sink не задан). */
        fun onSerialData(data: ByteArray)

        /** Изменение состояния соединения (может вызываться из любого потока). */
        fun onStateChanged(state: ConnState)

        /** Ошибка связи (может вызываться из любого потока). */
        fun onError(message: String)
    }

    companion object {
        /** Порт TCP-сервера беспроводного моста W80x (документация WWB). */
        const val DEFAULT_PORT = 3333

        /** Максимум полезных байт кадра WWB WRITE по TCP. */
        const val MAX_WRITE_PAYLOAD = 1024

        private const val CONNECT_TIMEOUT_MS = 6000
        private const val SOCKET_BUFFER = 8192
    }

    @Volatile
    var listener: Listener? = null

    /** Эксклюзивный перехват входящих байтов (движок WWB). */
    @Volatile
    private var byteSink: ((ByteArray) -> Unit)? = null

    private val writeLock = Any()

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var running = false

    @Volatile
    private var targetLabel: String = ""

    private var readerThread: Thread? = null

    override val maxWritePayload: Int
        get() = MAX_WRITE_PAYLOAD

    /** Текущая цель «host:port» (для лога и сообщений об ошибках). */
    fun target(): String = targetLabel

    override fun isConnected(): Boolean {
        val s = socket ?: return false
        return s.isConnected && !s.isClosed
    }

    override fun setByteSink(sink: ((ByteArray) -> Unit)?) {
        byteSink = sink
    }

    // ------------------------------------------------------------------ подключение

    /**
     * Подключиться к плате. Выполняется в отдельном потоке: установка
     * TCP-соединения может занимать секунды (DHCP/маршрутизация Wi-Fi).
     */
    fun connect(host: String, port: Int) {
        if (socket != null) {
            listener?.onError("Wi-Fi-соединение уже открыто — сначала отключитесь")
            return
        }
        if (host.isBlank() || port !in 1..65535) {
            listener?.onError("Неверный адрес: $host:$port")
            listener?.onStateChanged(ConnState.Disconnected)
            return
        }
        targetLabel = "$host:$port"
        listener?.onStateChanged(ConnState.Connecting(targetLabel))
        thread(name = "w80x-wifi-connect") {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                val input = BufferedInputStream(s.getInputStream(), SOCKET_BUFFER)
                socket = s
                running = true
                listener?.onStateChanged(ConnState.Connected(targetLabel, "TCP"))
                readerThread = thread(name = "w80x-wifi-reader") {
                    readLoop(input, s)
                }
            } catch (e: Exception) {
                closeSocket(s)
                if (socket == null) {
                    listener?.onError("Не удалось подключиться к $targetLabel: ${e.message}")
                    listener?.onStateChanged(ConnState.Disconnected)
                }
            }
        }
    }

    fun disconnect() {
        running = false
        val s = socket
        socket = null
        closeSocket(s) // закрываем сокет — read() читателя немедленно вернётся
        readerThread?.let {
            try {
                it.join(500)
            } catch (_: InterruptedException) {
            }
        }
        readerThread = null
        listener?.onStateChanged(ConnState.Disconnected)
    }

    // ------------------------------------------------------------------ чтение

    private fun readLoop(input: InputStream, s: Socket) {
        val buf = ByteArray(SOCKET_BUFFER)
        while (running && !s.isClosed) {
            val n = try {
                input.read(buf)
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
                break
            }
            if (n < 0) break
            if (n > 0) {
                val chunk = buf.copyOf(n)
                val sink = byteSink
                if (sink != null) sink(chunk) else listener?.onSerialData(chunk)
            }
        }
        val lost = running
        running = false
        closeSocket(s)
        if (socket === s) socket = null
        if (lost) {
            listener?.onError("Wi-Fi-соединение потеряно ($targetLabel)")
        }
        listener?.onStateChanged(ConnState.Disconnected)
    }

    // ------------------------------------------------------------------ запись

    override fun write(data: ByteArray, timeoutMs: Int) {
        val s = socket ?: throw IOException("Wi-Fi: соединение не открыто")
        synchronized(writeLock) {
            try {
                val out = s.getOutputStream()
                out.write(data)
                out.flush()
            } catch (e: Exception) {
                throw IOException("Wi-Fi: ошибка отправки: ${e.message}")
            }
        }
    }

    private fun closeSocket(s: Socket?) {
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }
}
