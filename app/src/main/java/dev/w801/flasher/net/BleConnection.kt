package dev.w801.flasher.net

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * BLE-транспорт: GATT-клиент к беспроводному мосту W80x.
 *
 * Сервис «WWB UART» (спецификация — docs/wwb-protocol.md):
 *  - Service  5a0f0001-8f2e-4c21-b57a-9c1f2a3b4d01
 *  - RX (телефон → плата, write)  5a0f0002-…
 *  - TX (плата → телефон, notify) 5a0f0003-…
 *
 * Подключение: connectGatt → обнаружение сервисов → запрос MTU 247 →
 * подписка на уведомления TX — после этого состояние Connected.
 *
 * Кадр WWB может быть больше MTU: write() режет данные на куски MTU-3
 * и ставит их в очередь; куски уходят write-with-response по одному
 * (onCharacteristicWrite подаёт следующий) — порядок сохраняется
 * характеристиками GATT, поэтому кадр прозрачно проходит по частям.
 *
 * Разрешения (BLUETOOTH_SCAN/CONNECT на Android 12+, локация ранее)
 * проверяются на стороне UI до вызова connect().
 */
@SuppressLint("MissingPermission")
class BleConnection(private val context: Context) : WirelessTransport {

    interface Listener {
        fun onSerialData(data: ByteArray)
        fun onStateChanged(state: ConnState)
        fun onError(message: String)
    }

    companion object {
        /** UUID сервиса «WWB UART» и его характеристик (см. docs/wwb-protocol.md). */
        val SERVICE_UUID: UUID = UUID.fromString("5a0f0001-8f2e-4c21-b57a-9c1f2a3b4d01")
        val RX_UUID: UUID = UUID.fromString("5a0f0002-8f2e-4c21-b57a-9c1f2a3b4d01")
        val TX_UUID: UUID = UUID.fromString("5a0f0003-8f2e-4c21-b57a-9c1f2a3b4d01")

        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val REQUESTED_MTU = 247

        /** Запас на заголовок кадра WWB: максимум payload WRITE = MTU - 3 - 6. */
        private const val MTU_RESERVE = 9
    }

    @Volatile
    var listener: Listener? = null

    @Volatile
    private var byteSink: ((ByteArray) -> Unit)? = null

    @Volatile
    private var gatt: BluetoothGatt? = null

    @Volatile
    private var rxChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var currentMtu = 23

    @Volatile
    private var connected = false

    @Volatile
    private var closing = false

    @Volatile
    private var targetLabel: String = ""

    private val writeQueue = ConcurrentLinkedQueue<ByteArray>()

    @Volatile
    private var writeInFlight = false

    override val maxWritePayload: Int
        get() = (currentMtu - MTU_RESERVE).coerceIn(20 - MTU_RESERVE, 1024)

    override fun isConnected(): Boolean = connected

    override fun setByteSink(sink: ((ByteArray) -> Unit)?) {
        byteSink = sink
    }

    /** Текущая цель (имя или адрес устройства). */
    fun target(): String = targetLabel

    // ------------------------------------------------------------------ подключение

    /** Подключиться к устройству по адресу. */
    fun connect(address: String, name: String?) {
        if (gatt != null || connected) {
            listener?.onError("BLE уже подключён — сначала отключитесь")
            return
        }
        val adapter = adapterOrNull()
        if (adapter == null || !adapter.isEnabled) {
            listener?.onError("Bluetooth недоступен или выключен")
            listener?.onStateChanged(ConnState.Disconnected)
            return
        }
        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            listener?.onError("Неверный адрес BLE-устройства: $address")
            listener?.onStateChanged(ConnState.Disconnected)
            return
        }
        targetLabel = if (!name.isNullOrBlank()) "$name (${device.address})" else device.address
        closing = false
        writeQueue.clear()
        writeInFlight = false
        listener?.onStateChanged(ConnState.Connecting(targetLabel))
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        val g = gatt
        connected = false
        closing = true
        gatt = null
        rxChar = null
        writeQueue.clear()
        writeInFlight = false
        if (g != null) {
            try {
                g.disconnect()
                g.close()
            } catch (_: Exception) {
            }
        }
        listener?.onStateChanged(ConnState.Disconnected)
    }

    private fun adapterOrNull(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    // ------------------------------------------------------------------ GATT-колбэки

    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // пауза на стабилизацию связи, как рекомендует документация Android
                    try {
                        Thread.sleep(600)
                    } catch (_: InterruptedException) {
                    }
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> onLinkLost(status)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener?.onError("Обнаружение сервисов не удалось (статус 0x%02X)".format(status))
                disconnect()
                return
            }
            val svc: BluetoothGattService = g.getService(SERVICE_UUID)
                ?: run {
                    listener?.onError(
                        "На устройстве нет сервиса WWB UART — это не прошивка беспроводного моста"
                    )
                    disconnect()
                    return
                }
            val rx = svc.getCharacteristic(RX_UUID)
            val tx = svc.getCharacteristic(TX_UUID)
            if (rx == null || tx == null) {
                listener?.onError("В сервисе WWB нет характеристик RX/TX")
                disconnect()
                return
            }
            rxChar = rx
            g.requestMtu(REQUESTED_MTU)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            currentMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
            subscribeTx(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != CCCD_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener?.onError("Не удалось включить уведомления TX (0x%02X)".format(status))
                disconnect()
                return
            }
            connected = true
            listener?.onStateChanged(ConnState.Connected(targetLabel, "BLE"))
            pumpQueue()
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid != TX_UUID) return
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            if (data.isEmpty()) return
            val sink = byteSink
            if (sink != null) sink(data) else listener?.onSerialData(data.copyOf())
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeInFlight = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // фрагмент потерян — канал unreliable; разрываем сессию:
                // для WWB это значит ошибку прошивки, для консоли — потерю байтов
                listener?.onError("BLE-запись не удалась (статус 0x%02X)".format(status))
            }
            pumpQueue()
        }
    }

    /** Ожидаемое отключение (disconnect()) не ругает и не дублирует состояние. */
    private fun onLinkLost(status: Int) {
        if (closing) return
        connected = false
        val g = gatt
        gatt = null
        rxChar = null
        writeQueue.clear()
        writeInFlight = false
        if (g != null) {
            try {
                g.disconnect()
                g.close()
            } catch (_: Exception) {
            }
        }
        listener?.onError("BLE-соединение потеряно (статус 0x%02X)".format(status))
        listener?.onStateChanged(ConnState.Disconnected)
    }

    private fun subscribeTx(g: BluetoothGatt) {
        val tx = g.getService(SERVICE_UUID)?.getCharacteristic(TX_UUID) ?: run {
            listener?.onError("Характеристика TX не найдена")
            disconnect()
            return
        }
        if (!g.setCharacteristicNotification(tx, true)) {
            listener?.onError("Не удалось подписаться на уведомления TX")
            disconnect()
            return
        }
        val descriptor = tx.getDescriptor(CCCD_UUID)
        if (descriptor == null) {
            // без CCCD многие периферии не шлют уведомления; но GATT-стек
            // некоторых плат и так доставляет их после setCharacteristicNotification
            connected = true
            listener?.onStateChanged(ConnState.Connected(targetLabel, "BLE"))
            pumpQueue()
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val ok = g.writeDescriptor(
                    descriptor,
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                )
                if (ok != android.bluetooth.BluetoothStatusCodes.SUCCESS) {
                    listener?.onError("Запись CCCD не принята")
                    disconnect()
                }
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                if (!g.writeDescriptor(descriptor)) {
                    listener?.onError("Запись CCCD не выполнена")
                    disconnect()
                }
            }
        } catch (e: SecurityException) {
            listener?.onError("Нет разрешения BLUETOOTH_CONNECT: ${e.message}")
            disconnect()
        }
    }

    // ------------------------------------------------------------------ запись

    override fun write(data: ByteArray, timeoutMs: Int) {
        if (!connected && writeQueue.isEmpty()) {
            throw java.io.IOException("BLE: соединение не открыто")
        }
        val chunkSize = (currentMtu - 3).coerceAtLeast(20)
        var off = 0
        while (off < data.size) {
            val n = minOf(chunkSize, data.size - off)
            writeQueue.add(data.copyOfRange(off, off + n))
            off += n
        }
        pumpQueue()
    }

    private fun pumpQueue() {
        if (writeInFlight) return
        val g = gatt ?: return
        val rx = rxChar ?: return
        val piece = writeQueue.poll() ?: return
        writeInFlight = true
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val result = g.writeCharacteristic(
                    rx, piece, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                )
                if (result != android.bluetooth.BluetoothStatusCodes.SUCCESS) {
                    writeInFlight = false
                }
            } else {
                @Suppress("DEPRECATION")
                rx.setValue(piece)
                @Suppress("DEPRECATION")
                rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                if (!g.writeCharacteristic(rx)) {
                    writeInFlight = false
                }
            }
        } catch (e: SecurityException) {
            writeInFlight = false
            listener?.onError("Нет разрешения BLUETOOTH_CONNECT: ${e.message}")
        } catch (_: Exception) {
            writeInFlight = false
        }
    }
}
