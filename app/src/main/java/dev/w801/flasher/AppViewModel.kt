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

/**
 * Действие второго блока вкладки «Прошивка»: заголовок блока интерактивный,
 * нажатие открывает меню выбора. Прошивка — уже реализована; стирание —
 * самостоятельное полное стирание Flash; чтение — в будущем.
 */
enum class FirmwareMode { FLASH, ERASE, READ }

/**
 * Общая ViewModel: владеет USB-соединением, логом монитора, настройками и
 * задачами прошивки и приёма дампа (переживает поворот экрана).
 */
class AppViewModel(app: Application) : AndroidViewModel(app), SerialConnection.Listener {

    data class SelectedFile(val uri: Uri?, val name: String, val size: Long, val assetName: String? = null, val targetBoardId: String? = null)
    data class DeviceItem(val driver: UsbSerialDriver, val label: String)

    companion object {
        private const val PREFS = "w801flasher"
        private const val MAX_MONITOR_LOG = 64 * 1024        // символов
        private const val MAX_FLASH_LOG = 32 * 1024          // символов

        private fun firmwareModeFromPrefs(s: String?): FirmwareMode =
            FirmwareMode.values().firstOrNull { it.name == s } ?: FirmwareMode.FLASH
    }

    val serial = SerialConnection(app)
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

    init {
        serial.listener = this
        serial.rtsInverted = invertRts
    }

    override fun onCleared() {
        serial.disconnect()
    }

    // ------------------------------------------------------------ настройки

    fun setFlashBaud(baud: Int) {
        flashBaud = baud
        prefs.edit().putInt("flash_baud", baud).apply()
    }

    fun setMonitorBaud(baud: Int) {
        monitorBaud = baud
        prefs.edit().putInt("monitor_baud", baud).apply()
        if (serial.port != null && flashJob?.isActive != true && dumpJob?.isActive != true) {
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

    fun refreshDevices() {
        viewModelScope.launch(Dispatchers.IO) {
            val items = (try {
                serial.listDrivers()
            } catch (_: Exception) {
                emptyList()
            }).map { DeviceItem(it, serial.deviceName(it.device)) }
            devices.postValue(items)
        }
    }

    fun connect(item: DeviceItem) {
        serial.rtsInverted = invertRts
        serial.requestConnect(item.driver, monitorBaud)
    }

    fun disconnect() = serial.disconnect()

    // ------------------------------------------------------------ файл прошивки

    /** Загружает встроенный образ, подготовленный Gradle отдельно под выбранную плату. */
    fun loadDemoFirmware() {
        if (flashJob?.isActive == true) return
        val b = board.value ?: Boards.W801
        val assetName = when (b.id) {
            Boards.W806.id -> "demo/W80xDemo-W806.fls"
            else -> "demo/W80xDemo-W801.fls"
        }
        try {
            val actualSize = getApplication<Application>().assets.open(assetName).use { input ->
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
                    throw IOException("Неверная сигнатура FLS")
                }
                var count = headerRead.toLong()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                }
                count
            }
            if (actualSize !in 31648L..b.flashBytes) {
                throw IOException(
                    "Недопустимый размер образа: $actualSize байт. Для ${b.displayName} допустимо 31648..${b.flashBytes} байт"
                )
            }
            selectedFile.value = SelectedFile(
                uri = null,
                name = assetName.substringAfterLast('/'),
                size = actualSize,
                assetName = assetName,
                targetBoardId = b.id
            )
            userMessage.value = "Загружен встроенный демо-образ для ${b.displayName}"
        } catch (e: Exception) {
            userMessage.value = "Не удалось загрузить демо-прошивку: ${e.message}"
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
        selectedFile.value = SelectedFile(uri, name, size)
        if (size < 16 * 1024) {
            userMessage.value = "Внимание: файл меньше 16 КБ — убедитесь, что это образ прошивки"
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

    // ------------------------------------------------------------ первичное программирование: secboot

    /** Имя встроенного образа secboot для выбранной платы (assets/first_boot). */
    fun secbootAssetName(): String = when ((board.value ?: Boards.W801).id) {
        Boards.W806.id -> "first_boot/W806_secboot.img"
        else -> "first_boot/w800_secboot.img"
    }

    /**
     * Записать/восстановить secboot из встроенного образа выбранной платы
     * (assets/first_boot). Обычный путь прошивки (XMODEM-1K) без выбора файла:
     * образ — один sub-image с заголовком 9FFFFFA0, записывается в Flash
     * по адресу 0x8002000. Стирание берётся по настройке «Стереть флеш перед
     * прошивкой»; перед вызовом UI предупреждает, что стирание нужно отключить
     * (иначе secboot опять удалится) и предлагает отключить его сразу.
     */
    fun writeSecboot() {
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
        val assetName = secbootAssetName()
        val size = try {
            assetImageSize(assetName)
        } catch (e: Exception) {
            userMessage.value = "Не удалось открыть образ secboot ($assetName): ${e.message}"
            return
        }
        startEngine { engine ->
            logFlash("=== Первичное программирование: secboot ===")
            logFlash("Плата: ${b.displayName} — ${b.chipLine}")
            logFlash("Образ: $assetName (${formatSize(size)}); запись в Flash по адресу 0x8002000")
            logFlash(
                "Автоматическое стирание: ${if (eraseBeforeFlash) "включено — secboot может быть стёрт перед записью" else "выключено"}"
            )
            engine.flashFile(
                { getApplication<Application>().assets.open(assetName) },
                size,
                eraseBeforeFlash,
                flashBaud,
                b.eraseCmd
            )
        }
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
        val resolver = getApplication<Application>().contentResolver
        val expectedFlashBytes = board.value?.flashBytes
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
        if (dumpJob?.isActive == true) {
            userMessage.value = "Идёт приём дампа — отправка текста временно недоступна"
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
        viewModelScope.launch(Dispatchers.IO) {
            serial.setRts(true)
            delay(60)
            serial.setRts(false)
            appendMonitor("» импульс RTS (сброс платы)\n")
        }
    }

    fun setRtsHold(hold: Boolean) {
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
                if (ch == '\n' || ch == '\t' || (ch in ' ' .. '~') || ch >= '\u00A0') ch else '·'
            )
        }
        appendMonitor(clean.toString())
    }

    override fun onSerialStateChanged(state: SerialConnection.State) {
        serialState.postValue(state)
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
