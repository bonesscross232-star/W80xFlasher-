package dev.w801.flasher.serial

import com.hoho.android.usbserial.driver.UsbSerialPort

/**
 * Посимвольное чтение из USB-порта с внутренним буфером:
 * данные, пришедшие сверх одного запрошенного байта, не теряются —
 * это важно для XMODEM (за ответом могут следовать 'C' и пр.).
 *
 * Используется движком прошивки, пока фоновый поток чтения монитора
 * приостановлен; для приёма дампа — запасной синхронный источник,
 * когда недоступен асинхронный AsyncSerialReader (Android до 13 или
 * мост без bulk-IN endpoint'а).
 */
class PortReader(
    private val port: UsbSerialPort,
    private val onRead: ((ByteArray, Int) -> Unit)? = null
) : ByteSource {

    private val buf = ByteArray(4096)
    private var pos = 0
    private var len = 0

    /**
     * Прочитать один байт.
     * @param timeoutMs сколько ждать данных.
     * @return 0..255 или -1, если за таймаут ничего не пришло.
     */
    override fun readByte(timeoutMs: Int): Int {
        if (pos >= len) {
            pos = 0
            len = port.read(buf, timeoutMs)
            if (len <= 0) return -1
            onRead?.invoke(buf.copyOf(len), len)
        }
        return buf[pos++].toInt() and 0xFF
    }

    /** Сбросить накопленный буфер (аналог empty_read() из flash.py). */
    fun drain() {
        pos = 0
        len = 0
    }
}
