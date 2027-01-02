package dev.w801.flasher

import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.PopupMenu
import android.widget.Spinner
import android.widget.TableRow
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import dev.w801.flasher.databinding.ActivityMainBinding
import dev.w801.flasher.serial.DumpEngine
import dev.w801.flasher.serial.FlashEngine
import dev.w801.flasher.serial.SerialConnection
import dev.w801.flasher.serial.W80xProtocol
import dev.w801.flasher.serial.UartLinkTestService

class MainActivity : AppCompatActivity() {

    companion object {
        private const val STATE_SELECTED_TAB = "selected_tab"
    }

    private lateinit var binding: ActivityMainBinding
    private val model: AppViewModel by viewModels()

    private var selectedDeviceId: Int = -1

    private val uartTestPrefs by lazy {
        getSharedPreferences("uart_link_test", MODE_PRIVATE)
    }
    private val uartTestPrefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            if (::binding.isInitialized) renderUartTestState()
        }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { model.pickFile(it) } }

    private val dumpFilePicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> uri?.let { model.startDump(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupNavigation()
        // Activity is recreated on orientation changes. Restore the selected
        // tab explicitly; the included screen visibility is not reliably tied
        // to BottomNavigationView's restored selection.
        val selectedTab = savedInstanceState?.getInt(STATE_SELECTED_TAB, R.id.nav_flash)
            ?: R.id.nav_flash
        binding.bottomNav.selectedItemId = selectedTab
        setupConnectionCard()
        setupFlashCard()
        setupMonitorCard()
        observeModel()
        updateButtons()

        // Android may launch this Activity from USB_DEVICE_ATTACHED.
        if (intent?.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED") {
            model.handleUsbDeviceAttached()
        } else {
            model.refreshDevices()
        }
    }

    override fun onResume() {
        super.onResume()
        uartTestPrefs.registerOnSharedPreferenceChangeListener(uartTestPrefsListener)
        renderUartTestState()
        // Also retry after returning from Android's USB mode/permission UI.
        model.refreshDevices(autoReconnect = true)
    }

    override fun onPause() {
        uartTestPrefs.unregisterOnSharedPreferenceChangeListener(uartTestPrefsListener)
        super.onPause()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED") {
            model.handleUsbDeviceAttached()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_SELECTED_TAB, binding.bottomNav.selectedItemId)
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // Restore the screen after Android restores the view hierarchy.
        showScreen(binding.bottomNav.selectedItemId)
    }

    // ------------------------------------------------------------------ навигация

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            showScreen(item.itemId)
            true
        }
    }

    private fun showScreen(itemId: Int) {
        when (itemId) {
            R.id.nav_flash -> {
                binding.screenFlash.root.isVisible = true
                binding.screenMonitor.root.isVisible = false
            }
            R.id.nav_monitor -> {
                binding.screenFlash.root.isVisible = false
                binding.screenMonitor.root.isVisible = true
            }
        }
    }

    // ------------------------------------------------------------------ карточка подключения

    private fun setupConnectionCard() {
        val card = binding.screenFlash

        // выбор платы: от неё зависят лимит файла, кадр стирания и таблица LED.
        // Перенесён из блока прошивки — теперь первый пункт блока «Подключение».
        val boardLabels = Boards.ALL.map { it.displayName }
        val boardAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, boardLabels)
        boardAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        card.spinnerBoard.adapter = boardAdapter
        val boardIdx = Boards.ALL.indexOfFirst { it.id == (model.board.value?.id ?: Boards.W801.id) }
        card.spinnerBoard.setSelection(if (boardIdx >= 0) boardIdx else 0)
        card.spinnerBoard.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, position: Int, id: Long
                ) {
                    val b = Boards.ALL.getOrNull(position) ?: return
                    if (b.id != model.board.value?.id) model.selectBoard(b.id)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        // скорость порта монитора
        setupIntSpinner(
            card.spinnerPortBaud,
            intArrayOf(115200, 230400, 460800, 921600),
            model.monitorBaud
        ) { model.setMonitorBaud(it) }

        binding.screenFlash.spinnerDevices.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, position: Int, id: Long
                ) {
                    val items = model.devices.value ?: emptyList()
                    selectedDeviceId = items.getOrNull(position)?.driver?.device?.deviceId ?: -1
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        card.btnRefreshDevices.setOnClickListener { model.refreshDevices() }

        card.btnConnect.setOnClickListener {
            if (model.serial.port == null) {
                val items = model.devices.value ?: emptyList()
                if (items.isEmpty()) {
                    model.userMessage.value = "Нет USB-устройств. Подключите плату и нажмите «Обновить»."
                    return@setOnClickListener
                }
                val pos = card.spinnerDevices.selectedItemPosition
                val item = items.getOrNull(pos) ?: return@setOnClickListener
                model.connect(item)
            } else {
                model.disconnect()
            }
        }
    }

    // ------------------------------------------------------------------ карточка действий: прошивка / стирание / чтение

    private fun setupFlashCard() {
        val card = binding.screenFlash

        // заголовок блока интерактивный: нажатие открывает меню выбора действия
        card.textFirmwareMode.setOnClickListener { anchor -> showFirmwareModeMenu(anchor) }

        card.btnPickFile.setOnClickListener {
            try {
                filePicker.launch(arrayOf("*/*"))
            } catch (_: Exception) {
                model.userMessage.value = "Не удалось открыть выбор файла"
            }
        }

        // скорости передачи: только те, что поддерживает ROM-загрузчик W801
        setupIntSpinner(card.spinnerFlashBaud, W80xProtocol.FLASH_BAUDS, model.flashBaud) {
            model.setFlashBaud(it)
        }

        card.switchErase.isChecked = model.eraseBeforeFlash
        card.switchErase.setOnCheckedChangeListener { _, checked ->
            model.setEraseBeforeFlash(checked)
        }

        card.switchInvertRts.isChecked = model.invertRts
        card.switchInvertRts.setOnCheckedChangeListener { _, checked ->
            model.setInvertRts(checked)
        }

        card.btnTest.setOnClickListener { model.testConnection() }
        card.btnFlash.setOnClickListener { checkBeforeFlash() }
        card.btnFullErase.setOnClickListener { showFullEraseConfirmation() }
        card.btnLoadDemoFirmware.setOnClickListener { model.loadDemoFirmware() }
        card.btnWriteSecboot.setOnClickListener { showFirstBootConfirmation() }
        // версия встроенного загрузчика SDK — строка в блоке «Первичное программирование»
        card.textBootloaderVersion.text =
            getString(R.string.bootloader_version_line, AppViewModel.BOOTLOADER_VERSION, AppViewModel.BOOTLOADER_SDK)
        // чтение — в будущем: кнопка-заглушка всегда неактивна
        card.btnReadFlash.isEnabled = false
    }

    /**
     * Предпроверки перед прошивкой выбранного файла: предупреждение, если
     * образ-приложение адресует Flash не туда, куда ждёт загрузчик SDK,
     * и если автоматическое стирание удалит записанный загрузчик.
     */
    private fun checkBeforeFlash() {
        if (model.selectedFile.value == null) {
            model.flash() // ViewModel сам сообщит «Сначала выберите файл»
            return
        }
        val imageAddr = model.selectedAppImageAddr()
        if (imageAddr != null && imageAddr != model.expectedAppAddr()) {
            showAddressMismatchDialog(imageAddr)
            return
        }
        checkEraseBeforeFlash()
    }

    /** Продолжение после «Прошить всё равно»: проверка стирания, затем прошивка. */
    private fun checkEraseBeforeFlash() {
        if (model.eraseBeforeFlash && model.selectedAppImageAddr() != null) {
            showEraseWipesBootloaderDialog()
        } else {
            model.flash()
        }
    }

    /** Диалог: адрес приложения в образе не совпадает с разделом app платы. */
    private fun showAddressMismatchDialog(imageAddr: Long) {
        val expected = model.expectedAppAddr()
        val b = model.board.value ?: Boards.W801
        android.app.AlertDialog.Builder(this)
            .setTitle("Адрес приложения не совпадает")
            .setMessage(
                "Образ адресует приложение на ${"0x%08X".format(imageAddr)}, а загрузчик SDK " +
                    "ищет его на ${"0x%08X".format(expected)} (плата ${b.displayName}).\n\n" +
                    "Такой адрес у прошивок под старый Secboot V0.6 (например, W80xDemo: " +
                    "0x80D0000 у W801/W800, 0x8010000 у W806). Запись пройдёт, но плата, " +
                    "скорее всего, не запустится и останется в режиме загрузки (cccc).\n\n" +
                    "Прошить всё равно?"
            )
            .setPositiveButton("Прошить всё равно") { _, _ -> checkEraseBeforeFlash() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Диалог: автоматическое стирание удалит загрузчик SDK перед прошивкой приложения. */
    private fun showEraseWipesBootloaderDialog() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Автоматическое стирание включено")
            .setMessage(
                "Перед прошивкой приложения (.img) отключите «${getString(R.string.erase_switch)}»: " +
                    "полное стирание удалит записанный загрузчик SDK — плата останется в " +
                    "режиме загрузки (cccc).\n\nОтключить стирание и прошить?"
            )
            .setPositiveButton("Отключить стирание и прошить") { _, _ ->
                model.setEraseBeforeFlash(false)
                binding.screenFlash.switchErase.isChecked = false
                model.flash()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Меню выбора действия по нажатию на заголовок второго блока. */
    private fun showFirmwareModeMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_firmware_mode, popup.menu)
        val current = model.firmwareMode.value ?: FirmwareMode.FLASH
        val currentId = when (current) {
            FirmwareMode.ERASE -> R.id.mode_erase
            FirmwareMode.READ -> R.id.mode_read
            else -> R.id.mode_flash
        }
        popup.menu.findItem(currentId).isChecked = true
        popup.setOnMenuItemClickListener { item ->
            val mode = when (item.itemId) {
                R.id.mode_erase -> FirmwareMode.ERASE
                R.id.mode_read -> FirmwareMode.READ
                else -> FirmwareMode.FLASH
            }
            model.setFirmwareMode(mode)
            true
        }
        popup.show()
    }

    /** Показать содержимое второго блока по выбранному действию. */
    private fun renderFirmwareMode(mode: FirmwareMode) {
        val flash = binding.screenFlash
        flash.textFirmwareMode.text = when (mode) {
            FirmwareMode.ERASE -> getString(R.string.firmware_mode_erase)
            FirmwareMode.READ -> getString(R.string.firmware_mode_read)
            else -> getString(R.string.firmware_mode_flash)
        }
        flash.layoutModeFlash.isVisible = mode == FirmwareMode.FLASH
        flash.layoutModeErase.isVisible = mode == FirmwareMode.ERASE
        flash.layoutModeRead.isVisible = mode == FirmwareMode.READ
        updateButtons()
    }

    private fun showFullEraseConfirmation() {
        val b = model.board.value ?: Boards.W801
        android.app.AlertDialog.Builder(this)
            .setTitle("Полное стирание Flash?")
            .setMessage(
                "Будут стерты все ${b.flashLabel} памяти платы ${b.displayName}: " +
                    "secboot, прошивка, настройки и пользовательские данные. " +
                    "Первичный ROM-загрузчик не стирается. " +
                    "Резервная копия автоматически не создаётся — сохраните нужные данные заранее."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Стереть") { _, _ -> model.fullErase() }
            .show()
    }

    /**
     * Подтверждение первичного программирования: загрузчик SDK + таблица
     * разделов (два образа, как последовательные -f у flash.py).
     */
    private fun showFirstBootConfirmation() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Записать/восстановить загрузчик SDK?")
            .setMessage(
                model.firstBootDescription() + "\n\n" +
                    "Образы записываются по очереди: загрузчик (0x8002000), затем таблица " +
                    "разделов (0xE000 — фиксированное смещение). После записи плата перезагружается; загрузчик ищет " +
                    "приложение по таблице разделов (раздел app @0x800F000).\n\n" +
                    "Для проверки после записи нажмите «Загрузить прошивку-мигалку (демо)»." +
                    if (model.eraseBeforeFlash) {
                        "\n\nВнимание: включено автоматическое стирание — вся флеш будет " +
                            "полностью очищена перед записью (для этого этапа это безопасно)."
                    } else ""
            )
            .setPositiveButton("Записать") { _, _ -> model.writeFirstBoot() }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ------------------------------------------------------------------ карточка монитора

    private val endingLabels = listOf("LF", "CRLF", "CR", "нет")
    private val endingValues = listOf("\n", "\r\n", "\r", "")

    private fun setupMonitorCard() {
        val card = binding.screenMonitor

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, endingLabels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        card.spinnerEnding.adapter = adapter

        card.btnSend.setOnClickListener { sendFromEditor() }
        card.editSend.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendFromEditor()
                true
            } else {
                false
            }
        }
        card.btnClear.setOnClickListener { model.clearMonitor() }
        card.btnRtsReset.setOnClickListener { model.pulseReset() }
        card.switchRts.setOnCheckedChangeListener { _, checked -> model.setRtsHold(checked) }

        card.btnUartTestStart.setOnClickListener {
            if (model.serial.port == null) {
                model.userMessage.value = "Сначала подключитесь к плате"
                return@setOnClickListener
            }
            try {
                UartLinkTestService.start(this)
                renderUartTestState()
            } catch (e: Exception) {
                model.userMessage.value = "Не удалось запустить UART-тест: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        card.btnUartTestStop.setOnClickListener {
            UartLinkTestService.stop(this)
        }
        card.btnUartTestReport.setOnClickListener { showUartTestReport() }

        card.btnDump.setOnClickListener {
            if (model.serial.port == null) {
                model.userMessage.value = "Сначала подключитесь к плате"
                return@setOnClickListener
            }
            val board = model.board.value ?: Boards.W801
            dumpFilePicker.launch(board.id.uppercase() + "-flash-dump.bin")
        }

        // Во время приёма — отменить (CAN + удаление частичного файла),
        // после терминальной фазы — скрыть строку результата
        card.btnDumpCancel.setOnClickListener {
            if (model.dumpRunning.value == true) model.cancelDump()
            else model.dismissDumpResult()
        }
    }

    private fun renderUartTestState() {
        if (!::binding.isInitialized) return
        val card = binding.screenMonitor
        val state = uartTestPrefs.getString("state", "IDLE") ?: "IDLE"
        val phase = uartTestPrefs.getString("phase", "") ?: ""
        val message = uartTestPrefs.getString("message", "") ?: ""
        val elapsed = uartTestPrefs.getLong("elapsed_ms", 0L)
        val rxBytes = uartTestPrefs.getLong("rx_bytes", 0L)
        val payloadBytes = uartTestPrefs.getLong("payload_bytes", 0L)
        val frames = uartTestPrefs.getLong("frames", 0L)
        val crcErrors = uartTestPrefs.getLong("crc_errors", 0L)
        val missing = uartTestPrefs.getLong("missing", 0L)
        val duplicates = uartTestPrefs.getLong("duplicates", 0L)
        val report = uartTestPrefs.getString("report", "") ?: ""

        val stateLabel = when (state) {
            "RUNNING", "STARTING" -> "Выполняется"
            "DONE" -> "Завершён успешно"
            "FAILED" -> "Ошибка"
            "CANCELED" -> "Остановлен"
            else -> "Не запускался"
        }
        val details = if (state == "IDLE") {
            stateLabel
        } else {
            buildString {
                append(stateLabel)
                if (phase.isNotBlank()) append(" · ").append(phase)
                append("\nВремя: ").append(elapsed / 1000).append(" с")
                append(" · RX: ").append(rxBytes).append(" Б")
                append(" · Данные: ").append(payloadBytes).append(" Б")
                append("\nКадры: ").append(frames)
                append(" · CRC: ").append(crcErrors)
                append(" · Потери: ").append(missing)
                append(" · Дубли: ").append(duplicates)
                if (message.isNotBlank()) append("\n").append(message)
            }
        }
        card.textUartTestStatus.text = details
        val running = state == "RUNNING" || state == "STARTING"
        card.btnUartTestStart.isVisible = !running
        card.btnUartTestStop.isVisible = running
        card.btnUartTestReport.isEnabled = report.isNotBlank()
        val operationBusy = model.activeOperation.value != null
        card.btnUartTestStart.isEnabled = model.serial.port != null && !operationBusy
    }

    private fun showUartTestReport() {
        val report = uartTestPrefs.getString("report", "").orEmpty()
        if (report.isBlank()) {
            model.userMessage.value = "Отчёт UART-теста пока отсутствует"
            return
        }
        val reportView = TextView(this).apply {
            text = report
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(24, 8, 24, 8)
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(reportView)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Отчёт UART-теста")
            .setView(scroll)
            .setPositiveButton("Закрыть", null)
            .show()
    }

    private fun sendFromEditor() {
        val card = binding.screenMonitor
        val text = card.editSend.text.toString()
        if (text.isEmpty()) return
        val ending = endingValues.getOrNull(card.spinnerEnding.selectedItemPosition) ?: "\n"
        model.sendMonitorText(text, ending)
        card.editSend.setText("")
    }

    // ------------------------------------------------------------------ наблюдение за моделью

    private fun observeModel() {
        val flash = binding.screenFlash
        val mon = binding.screenMonitor

        model.board.observe(this) { b ->
            renderLeds(b)
            flash.textEraseInfo.text = getString(R.string.erase_info, b.displayName, b.flashLabel)
        }

        model.firmwareMode.observe(this) { mode -> renderFirmwareMode(mode) }

        model.devices.observe(this) { items ->
            val labels = if (items.isEmpty()) {
                listOf(getString(R.string.no_devices))
            } else {
                items.map { it.label }
            }
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            flash.spinnerDevices.adapter = adapter
            val sel = items.indexOfFirst { it.driver.device.deviceId == selectedDeviceId }
            flash.spinnerDevices.setSelection(if (sel >= 0) sel else 0)
        }

        model.serialState.observe(this) { state ->
            when (state) {
                is SerialConnection.State.Connected -> {
                    flash.textConnStatus.text = "Подключено: ${state.device} @ ${state.baud}"
                    flash.btnConnect.text = getString(R.string.btn_disconnect)
                    mon.textConnInfo.text = "${state.device} @ ${state.baud}"
                }
                is SerialConnection.State.Connecting -> {
                    flash.textConnStatus.text = getString(R.string.status_connecting)
                    flash.btnConnect.text = getString(R.string.btn_disconnect)
                    mon.textConnInfo.text = getString(R.string.status_connecting)
                }
                else -> {
                    flash.textConnStatus.text = getString(R.string.status_disconnected)
                    flash.btnConnect.text = getString(R.string.btn_connect)
                    mon.textConnInfo.text = getString(R.string.status_disconnected)
                    if (mon.switchRts.isChecked) mon.switchRts.isChecked = false
                }
            }
            updateButtons()
        }

        model.selectedFile.observe(this) { f ->
            if (f == null) {
                flash.textFileName.text = getString(R.string.file_not_selected)
                flash.textFileInfo.isVisible = false
            } else {
                flash.textFileName.text = f.name
                flash.textFileInfo.isVisible = true
                val info = StringBuilder("Размер: ${model.formatSize(f.size)}")
                f.imageHeader?.let { h ->
                    val kind = when {
                        h.isBoot -> "загрузчик/secboot"
                        h.isApp -> "приложение"
                        h.isPartitionTable -> "таблица разделов"
                        else -> "тип ${h.type}"
                    }
                    info.append(" · образ W80x: $kind, Flash ${"0x%08X".format(h.flashAddr)}")
                }
                if (f.size < 16 * 1024) {
                    info.append(" — подозрительно мало для образа прошивки")
                }
                flash.textFileInfo.text = info.toString()
            }
            updateButtons()
        }

        model.flashRunning.observe(this) { running ->
            if (!running && mon.switchRts.isChecked) {
                mon.switchRts.isChecked = false
            }
            updateButtons()
        }

        model.dumpRunning.observe(this) { _ -> updateButtons() }

        model.activeOperation.observe(this) { updateButtons() }

        model.dumpProgress.observe(this) { p -> renderDumpProgress(p) }

        model.flashProgress.observe(this) { p ->
            when {
                p == null -> {
                    flash.textStep.text = getString(R.string.step_idle)
                    flash.progressFlash.isVisible = false
                    flash.textDetail.text = ""
                }
                p.phase == FlashEngine.Phase.TRANSFER && p.bytesTotal > 0 -> {
                    flash.progressFlash.isVisible = true
                    flash.progressFlash.isIndeterminate = false
                    flash.progressFlash.max = 100
                    val pct = (p.bytesDone * 100 / p.bytesTotal).toInt()
                    flash.progressFlash.setProgressCompat(pct, true)
                    flash.textStep.text = "Передача прошивки… $pct%"
                    flash.textDetail.text = transferDetail(p)
                }
                p.phase == FlashEngine.Phase.DONE || p.phase == FlashEngine.Phase.FAILED -> {
                    flash.progressFlash.isVisible = false
                    flash.textStep.text = p.message
                    flash.textDetail.text = ""
                }
                else -> {
                    flash.progressFlash.isVisible = true
                    flash.progressFlash.isIndeterminate = true
                    flash.textStep.text = p.message
                    flash.textDetail.text = ""
                }
            }
        }

        model.flashLog.observe(this) { text ->
            flash.textFlashLog.text = text
            flash.scrollFlashLog.post {
                flash.scrollFlashLog.fullScroll(View.FOCUS_DOWN)
            }
        }

        model.monitorText.observe(this) { text ->
            val sv = mon.scrollMonitor
            val view = mon.textMonitor
            val atBottom = !sv.canScrollVertically(1)
            val selectionStart = view.selectionStart
            val selectionEnd = view.selectionEnd
            val oldText = view.text.toString()
            val selectedText = if (
                selectionStart >= 0 && selectionEnd >= 0 && selectionStart != selectionEnd
            ) {
                oldText.substring(
                    minOf(selectionStart, selectionEnd),
                    maxOf(selectionStart, selectionEnd)
                )
            } else null
            val oldScrollY = sv.scrollY

            // setText() сбрасывает выделение. Восстанавливаем именно выбранный
            // фрагмент, а не старые индексы: буфер монитора может обрезать начало.
            if (oldText != text) {
                view.text = text
                if (!selectedText.isNullOrEmpty()) {
                    val newStart = text.indexOf(selectedText)
                    if (newStart >= 0) {
                        val spannable = view.text as? android.text.Spannable
                        spannable?.let {
                            android.text.Selection.setSelection(
                                it, newStart, newStart + selectedText.length
                            )
                        }
                    }
                }
            }

            if (atBottom && selectedText == null) {
                sv.post { sv.fullScroll(View.FOCUS_DOWN) }
            } else {
                sv.post { sv.scrollTo(sv.scrollX, oldScrollY) }
            }
        }

        model.userMessage.observe(this) { msg ->
            if (msg.isNotEmpty()) {
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                model.userMessage.value = ""
            }
        }
    }

    private fun transferDetail(p: FlashEngine.FlashProgress): String {
        val sb = StringBuilder()
        sb.append(model.formatSize(p.bytesDone))
            .append(" из ")
            .append(model.formatSize(p.bytesTotal))
        if (p.speedBps > 0) {
            sb.append(" · ").append(model.formatSize(p.speedBps)).append("/с")
            val remain = (p.bytesTotal - p.bytesDone) / p.speedBps
            sb.append(" · осталось ~")
                .append(if (remain >= 60) "${remain / 60} мин ${remain % 60} с" else "$remain с")
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ приём дампа: строка прогресса

    /** Показ/обновление строки приёма дампа (null — скрыть). */
    private fun renderDumpProgress(p: DumpEngine.DumpProgress?) {
        val mon = binding.screenMonitor
        if (p == null) {
            mon.layoutDump.isVisible = false
            return
        }
        mon.layoutDump.isVisible = true
        mon.textDumpStatus.text = dumpStatusLine(p)

        when (p.phase) {
            DumpEngine.Phase.WAIT_BEGIN -> {
                mon.progressDump.isVisible = true
                mon.progressDump.isIndeterminate = true
            }
            else -> setDumpBar(p)
        }

        val terminal = p.phase == DumpEngine.Phase.DONE ||
                p.phase == DumpEngine.Phase.FAILED ||
                p.phase == DumpEngine.Phase.CANCELED
        mon.btnDumpCancel.text = getString(
            if (terminal) R.string.btn_dump_dismiss else R.string.btn_dump_cancel
        )
    }

    private fun setDumpBar(p: DumpEngine.DumpProgress) {
        val mon = binding.screenMonitor
        if (p.bytesTotal > 0) {
            mon.progressDump.isVisible = true
            mon.progressDump.isIndeterminate = false
            mon.progressDump.max = 100
            mon.progressDump.progress = (p.bytesDone * 100 / p.bytesTotal).toInt()
        } else {
            mon.progressDump.isVisible = false
        }
    }

    private fun dumpStatusLine(p: DumpEngine.DumpProgress): String {
        if (p.phase == DumpEngine.Phase.RECEIVING && p.bytesTotal > 0) {
            val sb = StringBuilder(p.message)
            sb.append(' ')
                .append(model.formatSize(p.bytesDone))
                .append(" из ")
                .append(model.formatSize(p.bytesTotal))
                .append(" · ")
                .append((p.bytesDone * 100 / p.bytesTotal).toInt())
                .append('%')
            if (p.speedBps > 0) {
                sb.append(" · ").append(model.formatSize(p.speedBps)).append("/с")
            }
            return sb.toString()
        }
        return p.message
    }

    private fun updateButtons() {
        val connected = model.serial.port != null
        val running = model.flashRunning.value == true
        val dumping = model.dumpRunning.value == true
        val operationBusy = model.activeOperation.value != null
        val busy = running || dumping || operationBusy
        val flash = binding.screenFlash
        val mon = binding.screenMonitor

        // Все операции с портом взаимоисключающие, включая будущий фоновый тест.
        flash.btnFlash.isEnabled = connected && !busy && model.selectedFile.value != null
        flash.btnTest.isEnabled = connected && !busy
        flash.btnFullErase.isEnabled = connected && !busy
        flash.btnConnect.isEnabled = !busy
        flash.btnPickFile.isEnabled = !busy
        flash.btnLoadDemoFirmware.isEnabled = !busy
        flash.btnWriteSecboot.isEnabled = connected && !busy
        flash.btnReadFlash.isEnabled = false
        flash.spinnerBoard.isEnabled = !busy
        mon.btnSend.isEnabled = connected && !busy
        mon.btnRtsReset.isEnabled = connected && !busy
        mon.switchRts.isEnabled = connected && !busy
        mon.btnDump.isEnabled = connected && !busy

        // Clearing the terminal during a port-owning operation can erase
        // useful diagnostics. Keep Dump Cancel enabled so the user can stop it.
        mon.btnClear.isEnabled = !busy
        renderUartTestState()
    }

    // ------------------------------------------------------------------ вспомогательное

    /** Перестроить таблицу светодиодов под выбранную плату. */
    private fun renderLeds(b: BoardProfile) {
        val table = binding.screenFlash.tableLeds
        while (table.childCount > 1) table.removeViewAt(table.childCount - 1)
        val pad = (resources.displayMetrics.density * 2).toInt()
        for (led in b.leds) {
            val row = TableRow(this)
            for (text in listOf(led.label, led.pin, led.func)) {
                val tv = TextView(this)
                tv.layoutParams = TableRow.LayoutParams(
                    TableRow.LayoutParams.WRAP_CONTENT,
                    TableRow.LayoutParams.WRAP_CONTENT
                )
                tv.setPadding(pad, pad, pad, pad)
                tv.text = text
                row.addView(tv)
            }
            table.addView(row)
        }
        binding.screenFlash.textLedNote.text = b.ledNote
    }

    private fun setupIntSpinner(
        spinner: Spinner,
        values: IntArray,
        initial: Int,
        onSelected: (Int) -> Unit
    ) {
        val labels = values.map { it.toString() }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        val idx = values.indexOf(initial)
        spinner.setSelection(if (idx >= 0) idx else 0)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                onSelected(values[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }
}
