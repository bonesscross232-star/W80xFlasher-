package dev.w801.flasher.serial

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Owns the UART stress test independently of MainActivity.
 * The shared SerialConnectionManager keeps the USB connection alive while this
 * service holds a client reference. The test engine remains the sole port reader.
 */
class UartLinkTestService : Service(), UartLinkTestEngine.Listener {

    private lateinit var manager: SerialConnectionManager
    private var engine: UartLinkTestEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var clientAcquired = false
    private var started = false

    override fun onCreate() {
        super.onCreate()
        manager = SerialConnectionManager.get(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val activeEngine = engine
                if (activeEngine != null) {
                    activeEngine.stop()
                } else {
                    saveState("CANCELED", "Тест остановлен до начала обмена")
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            ACTION_START, null -> startTest(startId)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startTest(startId: Int) {
        if (started) return
        started = true
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .clear()
            .putString("state", "STARTING")
            .putString("phase", "PREPARING")
            .putString("message", "Подготовка UART-теста")
            .apply()
        createNotificationChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Подготовка UART-теста", true),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        )

        manager.acquireClient()
        clientAcquired = true

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "W80xFlasher:UartLinkTest"
        ).also { it.acquire() }

        val runner = UartLinkTestEngine(applicationContext)
        engine = runner
        if (!runner.start(this)) {
            saveState("FAILED", "Не удалось запустить тест: USB-порт не подключён или занят")
            updateNotification("Не удалось запустить: проверьте USB-порт", false)
            releaseResources()
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf(startId)
        }
    }

    override fun onProgress(progress: UartLinkTestEngine.Progress) {
        updateNotification(
            "${progress.phase}: ${progress.validFrames} кадров, ${progress.payloadBytesPerSecond} Б/с",
            true
        )
        saveProgress(progress)
    }

    override fun onFinished(result: UartLinkTestEngine.Result) {
        val state = if (result.success) "DONE" else if (result.canceled) "CANCELED" else "FAILED"
        saveResult(state, result)
        updateNotification(result.message, false)
        releaseResources()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun saveProgress(progress: UartLinkTestEngine.Progress) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString("state", "RUNNING")
            .putString("phase", progress.phase)
            .putLong("elapsed_ms", progress.elapsedMs)
            .putLong("rx_bytes", progress.bytesReceived)
            .putLong("payload_bytes", progress.payloadBytesReceived)
            .putLong("frames", progress.validFrames)
            .putLong("crc_errors", progress.crcErrors)
            .putLong("missing", progress.missingFrames)
            .putLong("duplicates", progress.duplicateFrames)
            .putLong("last_sequence", progress.lastSequence)
            .putString("message", progress.message)
            .apply()
    }

    private fun saveState(state: String, message: String) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
             .putString("state", state)
            .putString("phase", state)
            .putString("message", message)
            .apply()
    }

    private fun saveResult(state: String, result: UartLinkTestEngine.Result) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
             .putString("state", state)
            .putString("phase", state)
            .putString("message", result.message)
            .putLong("elapsed_ms", result.durationMs)
            .putLong("rx_bytes", result.bytesReceived)
            .putLong("payload_bytes", result.payloadBytesReceived)
            .putLong("payload_bps", result.payloadBytesPerSecond)
            .putLong("frames", result.validFrames)
            .putLong("crc_errors", result.crcErrors)
            .putLong("missing", result.missingFrames)
            .putLong("duplicates", result.duplicateFrames)
            .putLong("retries", result.retries)
            .putString("report", result.report)
            .putLong("test_id", result.testId)
            .apply()
    }

    private fun buildNotification(message: String, ongoing: Boolean): Notification {
        val stopIntent = Intent(this, UartLinkTestService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this, STOP_REQUEST,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(dev.w801.flasher.R.mipmap.ic_launcher)
            .setContentTitle("W80xFlasher · UART-тест")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .apply {
                if (ongoing) addAction(
                    android.R.drawable.ic_media_pause,
                    "Остановить",
                    stopPendingIntent
                )
            }
            .build()
    }

    private fun updateNotification(message: String, ongoing: Boolean) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(message, ongoing))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "UART-тест",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Состояние фонового теста связи с платой W80x"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun releaseResources() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
        if (clientAcquired) {
            manager.releaseClient()
            clientAcquired = false
        }
        engine = null
    }

    override fun onDestroy() {
        engine?.stop()
        releaseResources()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "dev.w801.flasher.action.UART_TEST_START"
        const val ACTION_STOP = "dev.w801.flasher.action.UART_TEST_STOP"
        private const val CHANNEL_ID = "uart_link_test"
        private const val NOTIFICATION_ID = 801
        private const val STOP_REQUEST = 802
        private const val PREFS = "uart_link_test"

        fun start(context: Context) {
            val intent = Intent(context, UartLinkTestService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, UartLinkTestService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
