package dev.w801.flasher

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.hoho.android.usbserial.driver.UsbSerialDriver
import dev.w801.flasher.serial.DumpEngine
import dev.w801.flasher.serial.FlashEngine
import dev.w801.flasher.serial.SerialConnection
import dev.w801.flasher.serial.SerialConnectionManager
import dev.w801.flasher.serial.W80xProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Действие второго блока вкладки «Прошивка»: заголовок блока интерактивный,
 * нажатие открывает меню выбора. Прошивка — уже реализована; стирание —
 * самостоятельное полное стирание Flash; чтение — в будущем.
 */
enum class FirmwareMode { FLASH, ERASE, READ }

/**
 * Общая ViewModel: использует процессный USB-менеджер, хранит UI-состояние,
 * настройки и задачи прошивки/дампа (переживает поворот экрана).
 */
class AppViewModel(app: Application) : AndroidViewModel(app), SerialConnection.Listener {

    data class SelectedFile(
        val uri: Uri?,
        val name: String,
        val size: Long,
        val assetName: String? = null,
        val targetBoardId: String? = null,
        /** Заголовок образа W80x (первые 64 байта), если распознан. */
        val imageHeader: ImageHeader? = null
    )

    /**
     * Распознанный 64-байтовый заголовок образа W80x (магия 9FFFFFA0).
     * Используется для предупреждений о несовпадении адреса приложения.
     */
    data class ImageHeader(
        /** 0 — загрузчик/secboot, 1 — приложение, 2 — таблица разделов. */
        val type: Int,
        /** XIP-адрес размещения во Flash (из заголовка образа). */
        val flashAddr: Long,
        /** Размер полезной нагрузки (поле len). */
        val payloadLen: Long
    ) {
        val isApp: Boolean get() = type == 1
        val isBoot: Boolean get() = type == 0
        val isPartitionTable: Boolean get() = type == 2
    }

    data class DeviceItem(val driver: UsbSerialDriver, val label: String)

    companion object {
        private const val PREFS = "w801flasher"
        private const val MAX_MONITOR_LOG = 64 * 1024        // символов
        private const val MAX_FLASH_LOG = 32 * 1024          // символов

        /** Встроенный загрузчик нового SDK (этап первичного программирования). */
        const val BOOTLOADER_VERSION = "Secboot Va.2"
        const val BOOTLOADER_SDK = "WM IoT SDK v2.4-rc (cf963cd)"
        const val BOOTLOADER_FLASH_ADDR = 0x08002000L
        const val PARTITION_TABLE_FLASH_ADDR = 0xE000L

        private fun firmwareModeFromPrefs(s: String?): FirmwareMode =
            FirmwareMode.values().firstOrNull { it.name == s } ?: FirmwareMode.FLASH
    }

    private val connectionManager = SerialConnectionManager.get(app)
    val serial: SerialConnection = connectionManager.serial
    val activeOperation: LiveData<String?> = connectionManager.operationState
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Выбранная плата (W801/W806) — определяет лимит файла, кадр стирания и LED-таблицу. */
    val board = MutableLiveData(Boards.byId(prefs.getString("board", null)))

    /** Выбранное действие второго блока вкладки «Прошивка» (сохраняется между запусками). */
    val firmwareMode = MutableLiveData(firmwareModeFromPrefs(prefs.getString("fw_mode", null)))

    val devices = MutableLiveData<List<DeviceItem>>(emptyList())
    val serialState = MutableLiveData<SerialConnection.State>(SerialConnection.State.Disconnected)
    val monitorText = MutableLiveData("")
    val flashLog = MutableLiveData("")
    val flashProgress = MutableLiveData<FlashEngine.FlashProgress?>(null)
    val selectedFile = MutableLiveData<SelectedFile?>(null)
    val userMessage = MutableLiveData("")
    val flashRunning = MutableLiveData(false)

    /** Прогресс приёма дампа: null — приёма не было; терминальные фазы (DONE/FAILED/CANCELED) держатся до следующего приёма. */
    val dumpProgress = MutableLiveData<DumpEngine.DumpProgress?>(null)
    val dumpRunning = MutableLiveData(false)

    var flashBaud: Int = prefs.getInt("flash_baud", W80xProtocol.BASE_BAUD)
        private set
    var monitorBaud: Int = prefs.getInt("monitor_baud", W80xProtocol.BASE_BAUD)
        private set
    var eraseBeforeFlash = prefs.getBoolean("erase", true)
        private set
    var invertRts = prefs.getBoolean("invert_rts", false)
        private set

    private var flashJob: Job? = null
    private var dumpJob: Job? = null

    private val monitorBuf = StringBuilder()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var monitorPostScheduled = false

    private val flashBuf = StringBuilder()

    // Prevent duplicate permission requests while USB is being re-enumerated.
    private val autoConnectPending = AtomicBoolean(false)
    @Volatile private var userDisconnected = false

    init {
        connectionManager.acquireClient()
        serial.addListener(this)
        serial.rtsInverted = invertRts
    }

    override fun onCleared() {
        // The service (if active) keeps its own manager client reference.
        serial.removeListener(this)
        connectionManager.releaseClient()
    }

    // ------------------------------------------------------------ настройки

    fun setFlashBaud(baud: Int) {
        flashBaud = baud
        prefs.edit().putInt("flash_baud", baud).apply()
    }

    fun setMonitorBaud(baud: Int) {
        monitorBaud = baud
        prefs.edit().putInt("monitor_baud", baud).apply()
        if (serial.port != null && flashJob?.isActive != true && dumpJob?.isActive != true && connectionManager.currentOperation() == null) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    serial.setBaud(baud)
                } catch (e: Exception) {
                    userMessage.postValue("Не удалось сменить скорость: ${e.message}")
                }
            }
        }
    }

    fun setEraseBeforeFlash(value: Boolean) {
        eraseBeforeFlash = value
        prefs.edit().putBoolean("erase", value).apply()
    }

    fun setInvertRts(value: Boolean) {
        invertRts = value
        serial.rtsInverted = value
        prefs.edit().putBoolean("invert_rts", value).apply()
    }

    /** Сменить действие второго блока (по нажатию на заголовок); сохраняется в настройках. */
    fun setFirmwareMode(mode: FirmwareMode) {
        if (firmwareMode.value == mode) return
        prefs.edit().putString("fw_mode", mode.name).apply()
        firmwareMode.value = mode
    }

    fun selectBoard(id: String) {
        val b = Boards.byId(id)
        prefs.edit().putString("board", b.id).apply()
        board.value = b
        // выбранный файл может не влезать во флеш новой платы
        val f = selectedFile.value
        if (f != null && (f.size > b.flashBytes || (f.targetBoardId != null && f.targetBoardId != b.id))) {
            selectedFile.value = null
            userMessage.value = if (f.targetBoardId != null) {
                "Встроенный образ ${f.name} сброшен: выбрана другая плата (${b.displayName})"
            } else {
                "Файл «${f.name}» (${formatSize(f.size)}) не помещается во флеш платы ${b.displayName} — выберите другой файл"
            }
        }
    }

    // ------------------------------------------------------------ устройства

    /**
     * Refresh the USB device list. When autoReconnect is requested, reconnect
     * only to the VID/PID pair explicitly selected by the user before.
     * A few short retries cover Android's delayed USB re-enumeration after
     * changing the phone's USB mode.
     */
    fun refreshDevices(autoReconnect: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            var items: List<DeviceItem> = emptyList()
            for (attempt in 0..3) {
                items = (try {
                    serial.listDrivers()
                } catch (_: Exception) {
                    emptyList()
                }).map { DeviceItem(it, serial.deviceName(it.device)) }

                if (items.isNotEmpty() || !autoReconnect || attempt == 3) break
                delay(250)
            }
            devices.postValue(items)
            if (autoReconnect) tryAutoReconnect(items)
        }
    }

    /** Called for Android's USB_DEVICE_ATTACHED activity intent. */
    fun handleUsbDeviceAttached() {
        userDisconnected = false
        refreshDevices(autoReconnect = true)
    }

    private fun tryAutoReconnect(items: List<DeviceItem>) {
        if (userDisconnected || serial.port != null ||
            serialState.value is SerialConnection.State.Connecting ||
            connectionManager.currentOperation() != null
        ) return

        val vendorId = prefs.getInt("last_usb_vendor_id", -1)
        val productId = prefs.getInt("last_usb_product_id", -1)
        if (vendorId < 0 || productId < 0) return

        val item = items.firstOrNull {
            it.driver.device.vendorId == vendorId &&
                it.driver.device.productId == productId
        } ?: return

        if (!autoConnectPending.compareAndSet(false, true)) return
        serial.rtsInverted = invertRts
        serial.requestConnect(item.driver, monitorBaud)
    }

    fun connect(item: DeviceItem) {
        if (connectionManager.currentOperation() != null) {
            userMessage.value = "Порт занят операцией: ${connectionManager.currentOperation()}"
            return
        }
        userDisconnected = false
        prefs.edit()
            .putInt("last_usb_vendor_id", item.driver.device.vendorId)
            .putInt("last_usb_product_id", item.driver.device.productId)
            .apply()
        autoConnectPending.set(true)
        serial.rtsInverted = invertRts
        serial.requestConnect(item.driver, monitorBaud)
    }

    fun disconnect() {
        if (connectionManager.currentOperation() != null) {
            userMessage.value = "Нельзя отключить порт во время операции: ${connectionManager.currentOperation()}"
            return
        }
        userDisconnected = true
        autoConnectPending.set(false)
        serial.disconnect()
    }

    // ------------------------------------------------------------ файл прошивки

    /** Загружает встроенный образ, подготовленный Gradle отдельно под выбранную плату. */
    fun loadDemoFirmware() {
        if (flashJob?.isActive == true) return
        val b = board.value ?: Boards.W801
        val assetName = when (b.id) {
            Boards.W806.id -> "demo/w80x_blinky_W806.fls"
            else -> "demo/w80x_blinky_W801.fls"
        }
        try {
            val app = getApplication<Application>()
            val structure = app.assets.open(assetName).use { scanImageSections(it) }
            val header = structure.firstHeader
            if (header == null || !header.isBoot) {
                throw IOException("Неверный заголовок демо-образа (ожидался загрузчик 9FFFFFA0)")
            }
            if (structure.truncated) {
                throw IOException("демо-образ повреждён: секция обрезана")
            }
            if (structure.trailing != 0L) {
                throw IOException(
                    "демо-образ повреждён: за секциями ещё ${structure.trailing} байт — " +
                        "загрузчик такой образ не примет"
                )
            }
            val actualSize = structure.readTotal
            if (actualSize !in 40_000L..b.flashBytes) {
                throw IOException(
                    "Недопустимый размер образа: $actualSize байт. Для ${b.displayName} допустимо 40000..${b.flashBytes} байт"
                )
            }
            selectedFile.value = SelectedFile(
                uri = null,
                name = assetName.substringAfterLast('/'),
                size = actualSize,
                assetName = assetName,
                targetBoardId = b.id,
                imageHeader = header
            )
            userMessage.value = "Загружен встроенный демо-образ для ${b.displayName}"
        } catch (e: Exception) {
            userMessage.value = "Не удалось загрузить демо-прошивку: ${e.message}. " +
                "Если APK собран без встроенных образов (локальная сборка без firmware/prebuilt/*.b64) — " +
                "соберите образы firmware/tools/build_blinky.sh или возьмите APK из CI"
        }
    }

    fun pickFile(uri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        var name = "firmware.bin"
        var size = 0L
        try {
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && !c.isNull(i)) name = c.getString(i) ?: name
                    val j = c.getColumnIndex(OpenableColumns.SIZE)
                    if (j >= 0 && !c.isNull(j)) size = c.getLong(j)
                }
            }
        } catch (_: Exception) {
        }
        if (size <= 0L) {
            userMessage.value = "Не удалось прочитать файл «$name» (пустой или недоступный)"
            return
        }
        val limit = (board.value ?: Boards.W801).flashBytes
        if (size > limit) {
            userMessage.value =
                "Файл «$name» (${formatSize(size)}) больше флеш-памяти платы (${(board.value ?: Boards.W801).flashLabel})"
            return
        }
        val structure = try {
            resolver.openInputStream(uri)?.use { scanImageSections(it) }
        } catch (_: Exception) {
            null
        }
        val header = structure?.firstHeader
        selectedFile.value = SelectedFile(uri, name, size, imageHeader = header)
        val notices = ArrayList<String>()
        if (size < 16 * 1024) {
            notices.add("файл меньше 16 КБ — убедитесь, что это образ прошивки")
        }
        if (structure != null && structure.sections > 0) {
            if (structure.truncated) {
                notices.add("составной образ обрезан посреди секции — плата его не примет")
            }
            if (structure.trailing > 0) {
                notices.add(
                    "за ${structure.sections} секци${if (structure.sections == 1) "ей" else "ями"} " +
                        "ещё ${formatSize(structure.trailing)} посторонних данных — загрузчик, " +
                        "скорее всего, отклонит образ"
                )
            }
        }
        if (header != null) {
            val b = board.value ?: Boards.W801
            if (header.isApp && header.flashAddr != b.appFlashAddr) {
                notices.add(
                    "образ адресует приложение на ${"0x%08X".format(header.flashAddr)}, " +
                        "а загрузчик SDK ждёт его на ${"0x%08X".format(b.appFlashAddr)} — " +
                        "при прошивке появится предупреждение"
                )
            }
            if (size > 64L + header.payloadLen) {
                notices.add("составной образ (FLS): за первой секцией есть ещё данные")
            }
        }
        userMessage.value = if (notices.isEmpty()) {
            "Файл «$name» выбран"
        } else {
            "Внимание: ${notices.joinToString("; ")}"
        }
    }

    // ------------------------------------------------------------ прошивка / тест

    fun flash() {
        val f = selectedFile.value
        if (f == null) {
            userMessage.value = "Сначала выберите файл прошивки"
            return
        }
        if (serial.port == null) {
            userMessage.value = "Сначала подключитесь к плате"
            return
        }
        if (flashJob?.isActive == true) return
        if (dumpJob?.isActive == true) {
            userMessage.value = "Дождитесь окончания приёма дампа"
            return
        }
        val b = board.value ?: Boards.W801
        if (f.targetBoardId != null && f.targetBoardId != b.id) {
            userMessage.value = "Образ предназначен для другой платы. Загрузите демо-прошивку заново."
            return
        }
        startEngine { engine ->
            logFlash("=== Плата: ${b.displayName} — ${b.chipLine} ===")
            logFlash("=== Прошивание: ${f.name} (${formatSize(f.size)}) ===")
            engine.flashFile(openStream(f), f.size, eraseBeforeFlash, flashBaud, b.eraseCmd)
        }
    }

    fun testConnection() {
        if (serial.port == null) {
            userMessage.value = "Сначала подключитесь к плате"
            return
        }
        if (flashJob?.isActive == true) return
        if (dumpJob?.isActive == true) {
            userMessage.value = "Дождитесь окончания приёма дампа"
            return
        }
        startEngine { engine ->
            logFlash("=== Тест связи ===")
            val banner = engine.flashTest()
            logFlash("Тест пройден. Баннер загрузчика: ${banner.ifEmpty { "(без текста)" }}")
        }
    }

    /** Полное стирание Flash отдельной операцией, без выбора файла прошивки. */
    fun fullErase() {
        if (serial.port == null) {
            userMessage.value = "Сначала подключитесь к плате"
            return
        }
        if (flashJob?.isActive == true) return
        if (dumpJob?.isActive == true) {
            userMessage.value = "Дождитесь окончания приёма дампа"
            return
        }
        val b = board.value ?: Boards.W801
        startEngine { engine ->
            logFlash("=== FULL ERASE: ${b.displayName} — ${b.chipLine} ===")
            logFlash("Размер Flash: ${formatSize(b.flashBytes)}")
            logFlash("Автоматическое стирание перед прошивкой не используется.")
            engine.fullErase(b.eraseCmd)
        }
    }

    // ------------------------------------------------------------ первичное программирование (загрузчик SDK)

    /** Строка версии встроенного загрузчика для UI. */
    val bootloaderLine: String
        get() = "$BOOTLOADER_VERSION · $BOOTLOADER_SDK"

    /** Ассеты первичного программирования выбранной платы (assets/first_boot). */
    fun firstBootAssetNames(): List<String> {
        val b = board.value ?: Boards.W801
        return listOf(
            "first_boot/bootloader_Secboot_Va.2.img",
            "first_boot/partition_table_${if (b.id == Boards.W806.id) "W806" else "W801"}.img"
        )
    }

    /** Описание этапа для диалога подтверждения (версия + адреса). */
    fun firstBootDescription(): String {
        val b = board.value ?: Boards.W801
        return "Плата: ${b.displayName}.\n" +
            "1) Загрузчик $BOOTLOADER_VERSION — Flash 0x8002000\n" +
            "2) Таблица разделов ${if (b.id == Boards.W806.id) "W806 (1 МБ)" else "W801 (2 МБ)"} — Flash 0xE000"
    }

    /**
     * Записать/восстановить загрузчик SDK с таблицей разделов: два образа
     * подряд, как последовательные -f у официального flash.py — загрузчик
     * (0x8002000), затем таблицу разделов (0xE000 — фиксированное смещение в SDK,
     * адрес в заголовке образа не используется). После записи плата
     * перезагружается и загрузчик сам ищет приложение по таблице разделов
     * (раздел app @0x800F000).
     */
    fun writeFirstBoot() {
        if (serial.port == null) {
            userMessage.value = "Сначала подключитесь к плате"
            return
        }
        if (flashJob?.isActive == true) return
        if (dumpJob?.isActive == true) {
            userMessage.value = "Дождитесь окончания приёма дампа"
            return
        }
        val b = board.value ?: Boards.W801
        val assets = firstBootAssetNames()
        val images = ArrayList<FlashEngine.FirstBootImage>()
        for (asset in assets) {
            val size = try {
                assetImageSize(asset)
            } catch (e: Exception) {
                userMessage.value = "Не удалось открыть встроенный образ ($asset): ${e.message}"
                return
            }
            images.add(
                FlashEngine.FirstBootImage(
                    label = asset.substringAfterLast('/'),
                    openStream = { getApplication<Application>().assets.open(asset) },
                    size = size
                )
            )
        }
        startEngine { engine ->
            logFlash("=== Первичное программирование: загрузчик SDK ===")
            logFlash("Плата: ${b.displayName} — ${b.chipLine}")
            logFlash("Загрузчик: $BOOTLOADER_VERSION ($BOOTLOADER_SDK), Flash 0x8002000")
            logFlash("Таблица разделов: ${assets[1].substringAfterLast('/')}, Flash 0xE000")
            logFlash(
                "Автоматическое стирание: ${if (eraseBeforeFlash) "включено — вся флеш будет очищена перед записью" else "выключено — остальное содержимое не затрагивается"}"
            )
            engine.flashFirstBoot(images, eraseBeforeFlash, flashBaud, b.eraseCmd)
        }
    }

    /** Адрес приложения в выбранном образе (если это образ-приложение .img). */
    fun selectedAppImageAddr(): Long? =
        selectedFile.value?.imageHeader?.takeIf { it.isApp }?.flashAddr

    /** Ожидаемый адрес приложения выбранной платы (раздел app таблицы разделов). */
    fun expectedAppAddr(): Long = (board.value ?: Boards.W801).appFlashAddr

    /** Сводка структуры составного образа .fls (цепочка секций с заголовками 9FFFFFA0). */
    private data class FlsStructure(
        val firstHeader: ImageHeader?,
        val sections: Int,
        /** Байты за концом последней распознанной секции (мусор/дополнение). */
        val trailing: Long,
        /** Секция обрезана — поток закончился внутри payload. */
        val truncated: Boolean,
        val readTotal: Long
    )

    /**
     * Пройти весь образ по цепочке секций: [64-байтовый заголовок][payload]…
     * Останавливается на первом заголовке без магии или на конце потока.
     */
    private fun scanImageSections(input: InputStream): FlsStructure {
        var readTotal = 0L
        var sectionEnd = 0L
        var sections = 0
        var truncated = false
        var firstHeader: ImageHeader? = null
        val hdr = ByteArray(64)
        val skip = ByteArray(8192)
        while (true) {
            var got = 0
            while (got < 64) {
                val n = input.read(hdr, got, 64 - got)
                if (n < 0) break
                got += n
            }
            readTotal += got
            if (got < 64) break
            if (hdr[0] != 0x9F.toByte() || hdr[1] != 0xFF.toByte() ||
                hdr[2] != 0xFF.toByte() || hdr[3] != 0xA0.toByte()
            ) break
            fun u16(o: Int) = ((hdr[o].toInt() and 0xFF) or ((hdr[o + 1].toInt() and 0xFF) shl 8))
            fun u32(o: Int): Long {
                var v = 0L
                for (k in 0..3) v = (v shl 8) or (hdr[o + 3 - k].toLong() and 0xFF)
                return v
            }
            val h = ImageHeader(type = u16(4), flashAddr = u32(0x10), payloadLen = u32(0x0c))
            if (firstHeader == null) firstHeader = h
            sections++
            sectionEnd += 64L + h.payloadLen
            var left = h.payloadLen
            while (left > 0) {
                val n = input.read(skip, 0, left.coerceAtMost(skip.size.toLong()).toInt())
                if (n < 0) { truncated = true; break }
                left -= n
                readTotal += n
            }
            if (truncated) break
        }
        return FlsStructure(firstHeader, sections, readTotal - sectionEnd, truncated, readTotal)
    }

    /** Размер встроенного образа с проверкой сигнатуры 9F FF FF A0 (как у демо-образа). */
    private fun assetImageSize(assetName: String): Long {
        getApplication<Application>().assets.open(assetName).use { input ->
            val header = ByteArray(4)
            var headerRead = 0
            while (headerRead < header.size) {
                val n = input.read(header, headerRead, header.size - headerRead)
                if (n < 0) break
                headerRead += n
            }
            if (headerRead != 4 ||
                header[0] != 0x9F.toByte() || header[1] != 0xFF.toByte() ||
                header[2] != 0xFF.toByte() || header[3] != 0xA0.toByte()
            ) {
                throw IOException("Неверная сигнатура образа")
            }
            var count = headerRead.toLong()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                count += n
            }
            return count
        }
    }

    private fun openStream(f: SelectedFile): () -> InputStream = {
        if (f.assetName != null) {
            getApplication<Application>().assets.open(f.assetName)
        } else {
            val uri = f.uri ?: throw IOException("Не указан источник файла")
            getApplication<Application>().contentResolver.openInputStream(uri)
                ?: throw IOException("Не удалось открыть выбранный файл")
        }
    }

    private fun startEngine(action: suspend (FlashEngine) -> Unit) {
        val operationOwner = "app-view-model:flash"
        if (!connectionManager.tryAcquireOperation(operationOwner)) {
            userMessage.value = "Порт занят другой операцией: ${connectionManager.currentOperation()}"
            return
        }
        flashRunning.value = true
        flashJob = viewModelScope.launch(Dispatchers.IO) {
            val engine = FlashEngine(serial, ::logFlash) { p -> flashProgress.postValue(p) }
            try {
                action(engine)
            } catch (e: FlashEngine.FlashException) {
                logFlash("ОШИБКА: ${e.message}")
                flashProgress.postValue(
                    FlashEngine.FlashProgress(FlashEngine.Phase.FAILED, e.message ?: "")
                )
            } catch (e: CancellationException) {
                logFlash("Прошивание прервано")
                flashProgress.postValue(
                    FlashEngine.FlashProgress(FlashEngine.Phase.FAILED, "Прервано пользователем")
                )
            } catch (e: Exception) {
                logFlash("ОШИБКА: ${e.message}")
                flashProgress.postValue(
                    FlashEngine.FlashProgress(FlashEngine.Phase.FAILED, e.message ?: "")
                )
            } finally {
                try {
                    serial.setBaud(monitorBaud)
                } catch (_: Exception) {
                }
                flashRunning.postValue(false)
            }
        }.also { job ->
            // Completion callback also runs if the ViewModel scope was already
            // cancelled before the coroutine body could enter its try/finally.
            job.invokeOnCompletion { connectionManager.releaseOperation(operationOwner) }
        }
    }

    // ------------------------------------------------------------ приём дампа Flash

    /**
     * Начать приём дампа Flash по протоколу WDMP в файл [uri]
     * (выбран через SAF, CreateDocument). Файл создаётся пустым и заполняется
     * поточно; при ошибке или отмене частичный файл удаляется.
     */
    fun startDump(uri: Uri) {
        if (serial.port == null) {
            userMessage.value = "Сначала подключитесь к плате"
            return
        }
        if (flashJob?.isActive == true) {
            userMessage.value = "Дождитесь окончания прошивания"
            return
        }
        if (dumpJob?.isActive == true) return
        val operationOwner = "app-view-model:dump"
        if (!connectionManager.tryAcquireOperation(operationOwner)) {
            userMessage.value = "Порт занят другой операцией: ${connectionManager.currentOperation()}"
            return
        }
        val resolver = getApplication<Application>().contentResolver
        val expectedFlashBytes = board.value?.flashBytes
        dumpProgress.value = null
        dumpRunning.value = true
        dumpJob = viewModelScope.launch(Dispatchers.IO) {
            val engine = DumpEngine(
                serial,
                ::logFlash,
                expectedFlashBytes = expectedFlashBytes
            ) { p -> dumpProgress.postValue(p) }
            try {
                engine.receiveDump(
                    openOutput = {
                        resolver.openOutputStream(uri, "w")
                            ?: throw IOException("Не удалось открыть выбранный файл для записи")
                    },
                    deleteOutput = {
                        try {
                            resolver.delete(uri, null, null)
                        } catch (_: Exception) {
                        }
                    }
                )
            } catch (e: DumpEngine.DumpException) {
                logFlash("ОШИБКА приёма дампа: ${e.message}")
            } catch (e: CancellationException) {
                logFlash("Приём дампа отменён")
            } catch (e: Exception) {
                logFlash("ОШИБКА приёма дампа: ${e.message}")
            } finally {
                dumpRunning.postValue(false)
            }
        }.also { job ->
            job.invokeOnCompletion { connectionManager.releaseOperation(operationOwner) }
        }
    }

    /** Отменить приём дампа (движок отправит прошивке CAN и удалит частичный файл). */
    fun cancelDump() {
        dumpJob?.let { if (it.isActive) it.cancel() }
    }

    /** Скрыть строку результата дампа после терминальной фазы (кнопка «Скрыть»). */
    fun dismissDumpResult() {
        dumpProgress.value = null
    }

    // ------------------------------------------------------------ монитор порта

    fun sendMonitorText(text: String, ending: String) {
        if (text.isEmpty()) return
        if (serial.port == null) {
            userMessage.value = "Порт не подключён"
            return
        }
        if (connectionManager.currentOperation() != null) {
            userMessage.value = "Порт занят операцией: ${connectionManager.currentOperation()}"
            return
        }
        val payload = (text + ending).toByteArray(Charsets.UTF_8)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                serial.write(payload)
                appendMonitor("» $text\n")
            } catch (e: Exception) {
                userMessage.postValue("Ошибка отправки: ${e.message}")
            }
        }
    }

    fun pulseReset() {
        if (serial.port == null) {
            userMessage.value = "Порт не подключён"
            return
        }
        if (connectionManager.currentOperation() != null) {
            userMessage.value = "Сброс недоступен во время операции: ${connectionManager.currentOperation()}"
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            serial.setRts(true)
            delay(60)
            serial.setRts(false)
            appendMonitor("» импульс RTS (сброс платы)\n")
        }
    }

    fun setRtsHold(hold: Boolean) {
        if (connectionManager.currentOperation() != null) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                serial.setRts(hold)
            } catch (_: Exception) {
            }
        }
    }

    fun clearMonitor() {
        synchronized(monitorBuf) { monitorBuf.setLength(0) }
        monitorText.value = ""
    }

    // ------------------------------------------------------------ SerialConnection.Listener

    override fun onSerialData(data: ByteArray) {
        // во время прошивки лог пишет движок, сырые байты не дублируем;
        // во время приёма дампа портом тоже владеет движок
        if (flashJob?.isActive == true || dumpJob?.isActive == true) return
        val decoded = String(data, Charsets.UTF_8).replace("\r", "")
        val clean = StringBuilder(decoded.length)
        for (ch in decoded) {
            clean.append(
                if (ch == '\n' || ch == '\t' || (ch in ' ' .. '~') || ch >= ' ') ch else '·'
            )
        }
        appendMonitor(clean.toString())
    }

    override fun onSerialStateChanged(state: SerialConnection.State) {
        serialState.postValue(state)
        if (state is SerialConnection.State.Connected ||
            state == SerialConnection.State.Disconnected
        ) {
            autoConnectPending.set(false)
        }
        if (state == SerialConnection.State.Disconnected) {
            // Refresh the list after detach; reconnect is triggered by the
            // subsequent USB attach intent or Activity resume.
            refreshDevices()
        }
    }

    override fun onSerialError(message: String) {
        userMessage.postValue(message)
    }

    // ------------------------------------------------------------ логи

    private fun logFlash(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        synchronized(flashBuf) {
            flashBuf.append(stamp).append("  ").append(line).append('\n')
            if (flashBuf.length > MAX_FLASH_LOG) {
                val cut = flashBuf.indexOf("\n", flashBuf.length / 2)
                if (cut >= 0) flashBuf.delete(0, cut + 1)
            }
        }
        flashLog.postValue(currentFlashLog())
        appendMonitor("» $line\n")
    }

    private fun currentFlashLog(): String =
        synchronized(flashBuf) { flashBuf.toString() }

    private fun appendMonitor(text: String) {
        synchronized(monitorBuf) {
            monitorBuf.append(text)
            if (monitorBuf.length > MAX_MONITOR_LOG) {
                monitorBuf.delete(0, monitorBuf.length - MAX_MONITOR_LOG)
            }
        }
        scheduleMonitorPost()
    }

    private fun scheduleMonitorPost() {
        if (monitorPostScheduled) return
        monitorPostScheduled = true
        mainHandler.postDelayed({
            monitorPostScheduled = false
            val text = synchronized(monitorBuf) { monitorBuf.toString() }
            monitorText.postValue(text)
        }, 100)
    }

    // ------------------------------------------------------------ утилиты

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f МБ".format(bytes / 1048576.0)
        bytes >= 1024 -> "%.1f КБ".format(bytes / 1024.0)
        else -> "$bytes Б"
    }
}
