package dev.w801.flasher.serial

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Управление USB-последовательным портом через usb-serial-for-android.
 *
 * Особенности:
 *  - фоновый поток чтения постоянно читает порт и отдаёт байты в [Listener.onSerialData]
 *    (монитор порта); на время прошивки он приостанавливается ([pauseReader]/[resumeReader]),
 *    и портом единолично владеет движок прошивки;
 *  - RTS/DTR: на китах HLK-W801-KIT v1.1 и HLK-W806-KIT линия RTS преобразователя
 *    CH340 заведена на RESET платы: активная (true) = плата удерживается в сбросе,
 *    false = плата работает. Флаг [rtsInverted] позволяет перевернуть полярность
 *    для иных плат;
 *  - CH9102 (1a86:55d3) добавлен в таблицу пробера как CH34x-совместимый.
 */
class SerialConnection(private val context: Context) {

    interface Listener {
        /** Новые данные из порта (вызывается из фонового потока, только пока reader активен). */
        fun onSerialData(data: ByteArray)

        /** Изменение состояния соединения (может вызываться из любого потока). */
        fun onSerialStateChanged(state: State)

        /** Ошибка связи (может вызываться из любого потока). */
        fun onSerialError(message: String)
    }

    sealed class State {
        object Disconnected : State()
        data class Connecting(val device: String) : State()
        data class Connected(val device: String, val baud: Int) : State()
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "dev.w801.flasher.USB_PERMISSION"
        private const val VENDOR_QINHENG = 0x1A86
        private const val PRODUCT_CH9102 = 0x55D3
    }

    /**
     * Legacy single-listener hook. New lifecycle owners should use addListener()
     * so an Activity/ViewModel and a foreground service can observe one port
     * without replacing each other's callbacks.
     */
    @Volatile
    var listener: Listener? = null

    private val observers = CopyOnWriteArraySet<Listener>()

    fun addListener(observer: Listener) {
        observers.add(observer)
    }

    fun removeListener(observer: Listener) {
        observers.remove(observer)
    }

    private fun notifySerialData(data: ByteArray) {
        listener?.let { primary ->
            try { primary.onSerialData(data) } catch (_: Exception) {}
        }
        observers.forEach { observer ->
            if (observer !== listener) {
                try { observer.onSerialData(data) } catch (_: Exception) {}
            }
        }
    }

    private fun notifySerialStateChanged(state: State) {
        listener?.let { primary ->
            try { primary.onSerialStateChanged(state) } catch (_: Exception) {}
        }
        observers.forEach { observer ->
            if (observer !== listener) {
                try { observer.onSerialStateChanged(state) } catch (_: Exception) {}
            }
        }
    }

    private fun notifySerialError(message: String) {
        listener?.let { primary ->
            try { primary.onSerialError(message) } catch (_: Exception) {}
        }
        observers.forEach { observer ->
            if (observer !== listener) {
                try { observer.onSerialError(message) } catch (_: Exception) {}
            }
        }
    }

    /** Инверсия полярности RTS (для плат, где схема сброса отличается). */
    @Volatile
    var rtsInverted = false

    @Volatile
    var port: UsbSerialPort? = null
        private set

    @Volatile
    var currentDevice: UsbDevice? = null
        private set

    @Volatile
    var currentBaud: Int = W80xProtocol.BASE_BAUD
        private set

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val defaultProber = UsbSerialProber.getDefaultProber()

    // CH9102 говорит на протоколе CH34x, но отсутствует в стандартной таблице
    private val extraProber = UsbSerialProber(ProbeTable().apply {
        addProduct(VENDOR_QINHENG, PRODUCT_CH9102, Ch34xSerialDriver::class.java)
    })

    private var usbConnection: android.hardware.usb.UsbDeviceConnection? = null

    @Volatile
    private var running = false

    @Volatile
    private var readerPaused = false

    private var readerThread: Thread? = null
    private val readerLock = ReentrantLock()
    private val readerCondition = readerLock.newCondition()
    // Сериализует read() монитора с передачей владения портом движкам.
    private val readerIoLock = Any()

    // ------------------------------------------------------------------ поиск устройств

    /** Список доступных USB-serial устройств (CH340, CH9102, CP210x, FTDI, PL2303, CDC). */
    fun listDrivers(): List<UsbSerialDriver> {
        val result = defaultProber.findAllDrivers(usbManager).toMutableList()
        val known = result.map { it.device.deviceId }.toSet()
        result += extraProber.findAllDrivers(usbManager).filter { it.device.deviceId !in known }
        return result
    }

    fun deviceName(device: UsbDevice): String {
        val name = device.productName ?: "USB-устройство"
        return "%s (%04X:%04X)".format(name, device.vendorId, device.productId)
    }

    // ------------------------------------------------------------------ подключение

    /**
     * Подключиться к устройству. При необходимости запрашивает у пользователя
     * разрешение на доступ к USB (стандартный диалог Android).
     */
    fun requestConnect(driver: UsbSerialDriver, baud: Int) {
        val device = driver.device
        if (port != null) {
            notifySerialError("Порт уже открыт — сначала отключитесь")
            return
        }
        if (usbManager.hasPermission(device)) {
            openPort(driver, baud)
            return
        }
        notifySerialStateChanged(State.Connecting(deviceName(device)))

        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, received: Intent) {
                if (received.action != ACTION_USB_PERMISSION) return
                try {
                    context.unregisterReceiver(this)
                } catch (_: Exception) {
                }
                if (received.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    openPort(driver, baud)
                } else {
                    notifySerialStateChanged(State.Disconnected)
                    notifySerialError("Доступ к USB-устройству не выдан")
                }
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_EXPORTED
        )
        usbManager.requestPermission(device, pendingIntent)
    }

    private fun openPort(driver: UsbSerialDriver, baud: Int) {
        val device = driver.device
        val connection = usbManager.openDevice(device)
        if (connection == null) {
            notifySerialError("Не удалось открыть USB-устройство (openDevice = null)")
            notifySerialStateChanged(State.Disconnected)
            return
        }
        try {
            val p = driver.ports.firstOrNull()
                ?: throw IOException("У устройства нет последовательного порта")
            p.open(connection)
            p.setParameters(baud, UsbSerialPort.DATABITS_8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            try {
                p.dtr = false   // DTR неактивна
                p.rts = false   // RTS неактивна -> плата не в сбросе и работает
            } catch (_: Exception) {
            }

            stopReader()
            port = p
            usbConnection = connection
            currentDevice = device
            currentBaud = baud
            startReader()

            notifySerialStateChanged(State.Connected(deviceName(device), baud))
        } catch (e: Exception) {
            notifySerialError("Ошибка открытия порта: ${e.message}")
            try {
                connection.close()
            } catch (_: Exception) {
            }
            notifySerialStateChanged(State.Disconnected)
        }
    }

    /** Обработать отключение USB-устройства (broadcast ACTION_USB_DEVICE_DETACHED). */
    fun handleDetached(device: UsbDevice) {
        if (port != null && currentDevice?.deviceId == device.deviceId) {
            disconnect()
        }
    }

    fun disconnect() {
        stopReader()
        val p = port
        port = null
        currentDevice = null
        usbConnection?.let {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        usbConnection = null
        if (p != null) {
            try {
                p.close()
            } catch (_: Exception) {
            }
        }
        notifySerialStateChanged(State.Disconnected)
    }

    // ------------------------------------------------------------------ поток чтения (монитор)

    private fun startReader() {
        running = true
        readerPaused = false
        readerThread = thread(name = "w80x-serial-reader") { readLoop() }
    }

    private fun stopReader() {
        running = false
        readerPaused = false
        readerLock.lock()
        try {
            readerPaused = false
            readerCondition.signalAll()
        } finally {
            readerLock.unlock()
        }
        readerThread?.let {
            try {
                it.join(500)
            } catch (_: InterruptedException) {
            }
        }
        readerThread = null
    }

    private fun readLoop() {
        val buf = ByteArray(4096)
        while (running) {
            readerLock.lock()
            try {
                while (readerPaused && running) {
                    try {
                        readerCondition.await(200, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            } finally {
                readerLock.unlock()
            }
            if (!running) break
            val p = port ?: break
            try {
                // Повторно проверяем pause уже под I/O-блокировкой: иначе
                // поток мог пройти проверку выше и начать read() после того,
                // как DumpEngine/FlashEngine получили порт.
                synchronized(readerIoLock) {
                    if (running && !readerPaused) {
                        val n = p.read(buf, 20)
                        if (n > 0) {
                            // Callback тоже входит в критическую секцию:
                            // pauseReader() не вернётся, пока последний пакет
                            // монитора не будет передан владельцу UI.
                            notifySerialData(buf.copyOf(n))
                        }
                    }
                }
            } catch (e: IOException) {
                if (running) {
                    running = false
                    port = null
                    currentDevice = null
                    try {
                        p.close()
                    } catch (_: Exception) {
                    }
                    usbConnection?.let {
                        try {
                            it.close()
                        } catch (_: Exception) {
                        }
                    }
                    usbConnection = null
                    notifySerialError("Соединение потеряно: ${e.message}")
                    notifySerialStateChanged(State.Disconnected)
                }
                return
            }
        }
    }

    /** Приостановить фоновое чтение (на время прошивки порт читает движок). */
    fun pauseReader() {
        readerLock.lock()
        try {
            readerPaused = true
        } finally {
            readerLock.unlock()
        }
        // Ждём завершения текущего read() и гарантируем, что после
        // возврата из pauseReader() монитор больше не обращается к порту.
        synchronized(readerIoLock) { /* barrier */ }
    }

    fun resumeReader() {
        readerLock.lock()
        try {
            readerPaused = false
            readerCondition.signalAll()
        } finally {
            readerLock.unlock()
        }
    }

    // ------------------------------------------------------------------ асинхронное чтение (путь дампа)

    /**
     * Асинхронный читатель bulk-IN endpoint'а моста для приёма дампа: запросы
     * UsbRequest стоят в очереди ядра постоянно, поэтому непрерывный поток
     * DATA-кадров WDMP не зависит от пауз приложения и не теряется в буфере
     * моста (см. AsyncSerialReader). Требует UsbRequest-API Android 13 (33).
     *
     * @return читатель, либо null — на Android до 13, у устройства нет
     *         bulk-IN endpoint'а или ядро не приняло запросы: вызывающий код
     *         откатывается на синхронный PortReader.
     */
    fun openAsyncReader(onChunk: (ByteArray, Int) -> Unit): AsyncSerialReader? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val connection = usbConnection ?: return null
        val device = currentDevice ?: return null
        // UsbDevice не имеет getInterfaces(): интерфейсы достаются по индексу
        // через getInterface(i)/interfaceCount, endpoint'ы — аналогично.
        val endpoint = (0 until device.interfaceCount).asSequence()
            .map(device::getInterface)
            .flatMap { iface ->
                (0 until iface.endpointCount).asSequence().map(iface::getEndpoint)
            }
            .firstOrNull { ep ->
                ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    ep.direction == UsbConstants.USB_DIR_IN
            } ?: return null
        val reader = AsyncSerialReader(connection, endpoint, onChunk)
        if (!reader.start()) {
            reader.close()
            return null
        }
        return reader
    }

    // ------------------------------------------------------------------ операции с портом

    fun write(data: ByteArray, timeoutMs: Int = 1000) {
        val p = port ?: throw IOException("Порт не открыт")
        p.write(data, timeoutMs)
    }

    fun setBaud(baud: Int) {
        val p = port ?: throw IOException("Порт не открыт")
        p.setParameters(baud, UsbSerialPort.DATABITS_8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        currentBaud = baud
    }

    /**
     * Управление RTS в терминах платы: reset = true — плата удерживается в сбросе.
     * Учитывает [rtsInverted] (на китах W801/W806 инверсия не нужна).
     */
    fun setRts(reset: Boolean) {
        val p = port ?: return
        val active = if (rtsInverted) !reset else reset
        p.rts = active
    }

    fun setDtr(active: Boolean) {
        val p = port ?: return
        p.dtr = active
    }
}
