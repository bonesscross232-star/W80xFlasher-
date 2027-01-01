package dev.w801.flasher.serial

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-wide owner of the USB-UART connection.
 *
 * The connection must outlive an Activity/ViewModel while a foreground service
 * is running. This manager keeps exactly one SerialConnection instance and
 * handles USB detach broadcasts independently of the UI lifecycle.
 */
class SerialConnectionManager private constructor(context: Context) {

    private val appContext = context.applicationContext

    val serial = SerialConnection(appContext)

    private val activeOperation = AtomicReference<String?>(null)
    val operationState = MutableLiveData<String?>(null)
    private val ownershipLock = Any()
    private var clientCount = 0

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            device?.let { serial.handleDetached(it) }
        }
    }

    init {
        // Registered against the application context: it remains active when
        // MainActivity is stopped or destroyed while a service owns the port.
        ContextCompat.registerReceiver(
            appContext,
            detachReceiver,
            IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    /**
     * Keep the shared connection alive while a UI model or service needs it.
     * Each acquireClient() must be paired with releaseClient().
     */
    fun acquireClient() {
        synchronized(ownershipLock) {
            clientCount++
        }
    }

    fun releaseClient() {
        synchronized(ownershipLock) {
            if (clientCount > 0) clientCount--
            if (clientCount == 0 && activeOperation.get() == null) {
                serial.disconnect()
            }
        }
    }

    /**
     * Acquire the single hardware-operation slot (flash, dump or stress test).
     * The owner token must be reused for the matching releaseOperation() call.
     */
    fun tryAcquireOperation(owner: String): Boolean {
        require(owner.isNotBlank()) { "Operation owner must not be blank" }
        val acquired = activeOperation.compareAndSet(null, owner)
        if (acquired) operationState.postValue(owner)
        return acquired
    }

    fun releaseOperation(owner: String) {
        if (activeOperation.compareAndSet(owner, null)) {
            operationState.postValue(null)
            synchronized(ownershipLock) {
                if (clientCount == 0 && activeOperation.get() == null) serial.disconnect()
            }
        }
    }

    fun currentOperation(): String? = activeOperation.get()

    companion object {
        @Volatile
        private var instance: SerialConnectionManager? = null

        fun get(context: Context): SerialConnectionManager =
            instance ?: synchronized(this) {
                instance ?: SerialConnectionManager(context).also { instance = it }
            }
    }
}
