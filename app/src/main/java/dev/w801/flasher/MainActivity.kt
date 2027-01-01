package dev.w801.flasher

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.Spinner
import android.widget.TableRow
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import dev.w801.flasher.databinding.ActivityMainBinding
import dev.w801.flasher.net.BleConnection
import dev.w801.flasher.net.ConnState
import dev.w801.flasher.serial.DumpEngine
import dev.w801.flasher.serial.FlashEngine
import dev.w801.flasher.serial.W80xProtocol

class MainActivity : AppCompatActivity() {

    companion object {
        private const val STATE_SELECTED_TAB = "selected_tab"
    }

    private lateinit var binding: ActivityMainBinding
    private val model: AppViewModel by viewModels()

    private var selectedDeviceId: Int = -1

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { model.pickFile(it) } }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            openBleScanDialog()
        } else {
            model.userMessage.value = "Для поиска Bluetooth-устройств нужны разрешения Bluetooth"
        }
    }

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (UsbManager.ACTION_USB_DEVICE_DETACHED == intent.action) {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                device?.let { model.serial.handleDetached(it) }
                model.refreshDevices()
            }
        }
    }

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

        ContextCompat.registerReceiver(
            this, detachReceiver,
            IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_EXPORTED
        )

        // если приложение открылось подключением платы (USB_DEVICE_ATTACHED)
        model.refreshDevices()
    }

    override fun onResume() {
        super.onResume()
        model.refreshDevices()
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

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(detachReceiver)
        } catch (_: Exception) {
        }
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

        // тип подключения: USB — первичное программирование; Wi-Fi и Bluetooth —
        // беспроводная связь с платой (прошивка-мост w80x_wireless_bridge, протокол WWB)
        val connType = model.connectionType.value ?: ConnectionType.USB
        card.chipGroupConnectionType.check(
            when (connType) {
                ConnectionType.USB -> R.id.chip_conn_usb
                ConnectionType.WIFI -> R.id.chip_conn_wifi
                ConnectionType.BLUETOOTH -> R.id.chip_conn_bluetooth
            }
        )
        card.chipGroupConnectionType.setOnCheckedStateChangeListener { _, checkedIds ->
            val t = when (checkedIds.firstOrNull()) {
                R.id.chip_conn_wifi -> ConnectionType.WIFI
                R.id.chip_conn_bluetooth -> ConnectionType.BLUETOOTH
                else -> ConnectionType.USB
            }
            if (t != model.connectionType.value) model.setConnectionType(t)
        }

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

        // скорость порта монитора (USB)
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

        // адрес платы для Wi-Fi (сохраняется между запусками)
        card.editWifiHost.setText(model.wifiHost)

        // выбор BLE-устройства открывает сканирование (сервис WWB UART)
        card.btnBlePick.setOnClickListener { openBlePicker() }

        card.btnConnect.setOnClickListener {
            val type = model.connectionType.value ?: ConnectionType.USB
            val connected = model.connectionReady()
            if (connected) {
                model.disconnect()
                return@setOnClickListener
            }
            when (type) {
                ConnectionType.USB -> {
                    val items = model.devices.value ?: emptyList()
                    if (items.isEmpty()) {
                        model.userMessage.value =
                            "Нет USB-устройств. Подключите плату и нажмите «Обновить»."
                        return@setOnClickListener
                    }
                    val pos = card.spinnerDevices.selectedItemPosition
                    val item = items.getOrNull(pos) ?: return@setOnClickListener
                    model.connect(item)
                }
                ConnectionType.WIFI -> {
                    model.connectWifi(card.editWifiHost.text?.toString() ?: "")
                }
                ConnectionType.BLUETOOTH -> {
                    openBlePicker()
                }
            }
        }
    }

    // ------------------------------------------------------------------ BLE: выбор устройства

    /** Открыть выбор BLE-устройства, при необходимости запросив разрешения. */
    private fun openBlePicker() {
        val perms = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) openBleScanDialog() else blePermissionLauncher.launch(missing.toTypedArray())
    }

    private var bleScanDialog: android.app.AlertDialog? = null
    private var bleScanner: android.bluetooth.le.BluetoothLeScanner? = null
    private val bleScanResults = LinkedHashMap<String, Pair<BluetoothDevice, String>>()
    private var bleScanAdapter: ArrayAdapter<String>? = null

    /** Диалог сканирования: ищем устройства с сервисом «WWB UART» и подключаемся по выбору. */
    @SuppressLint("MissingPermission")
    private fun openBleScanDialog() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null) {
            model.userMessage.value = "Bluetooth не поддерживается устройством"
            return
        }
        if (!adapter.isEnabled) {
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) {
            }
            model.userMessage.value = "Включите Bluetooth и попробуйте снова"
            return
        }
        stopBleScan()
        bleScanResults.clear()
        val labels = ArrayList<String>()
        bleScanAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val list = ListView(this).apply {
            this.adapter = bleScanAdapter
            onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
                val entry = bleScanResults.values.toList().getOrNull(position) ?: return@OnItemClickListener
                stopBleScan()
                bleScanDialog?.dismiss()
                model.connectBle(entry.first.address, entry.second)
            }
        }
        bleScanDialog = android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.ble_scan_title))
            .setMessage(getString(R.string.ble_scan_hint))
            .setView(list)
            .setNegativeButton(android.R.string.cancel) { _, _ -> stopBleScan() }
            .setOnDismissListener { stopBleScan() }
            .show()

        val filters = listOf(
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(BleConnection.SERVICE_UUID))
                .build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .build()
        try {
            val scanner = adapter.bluetoothLeScanner
            bleScanner = scanner
            scanner?.startScan(filters, settings, bleScanCallback)
        } catch (e: Exception) {
            model.userMessage.value = "Не удалось начать сканирование: ${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        try {
            bleScanner?.stopScan(bleScanCallback)
        } catch (_: Exception) {
        }
        bleScanner = null
    }

    private val bleScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name ?: result.scanRecord?.deviceName ?: ""
            runOnUiThread {
                bleScanResults[device.address] = device to name
                bleScanAdapter?.let { a ->
                    a.clear()
                    a.addAll(bleScanResults.values.map { (d, n) ->
                        (n.ifBlank { "Без имени" }) + " · ${d.address}"
                    })
                }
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
        // беспроводная связь — сводка о Wi-Fi/BLE и границах (первичное — USB)
        card.btnWireless.setOnClickListener { showWirelessDialog() }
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

    /** Отражает выбранный тип подключения: подсказка, ввод адреса Wi-Fi, выбор BLE, RTS-контролы монитора. */
    private fun renderConnectionType(type: ConnectionType) {
        val flash = binding.screenFlash
        val mon = binding.screenMonitor
        flash.textWirelessHint.isVisible = type != ConnectionType.USB
        flash.layoutWifiHost.isVisible = type == ConnectionType.WIFI
        flash.btnBlePick.isVisible = type == ConnectionType.BLUETOOTH
        flash.btnBlePick.text = if (model.bleDeviceAddress.isNotEmpty()) {
            getString(R.string.ble_picked, model.bleDeviceName.ifBlank { model.bleDeviceAddress })
        } else {
            getString(R.string.btn_ble_pick)
        }
        // сброс по RTS существует только у USB-моста — для беспроводных скрываем
        mon.switchRts.isVisible = type == ConnectionType.USB
        mon.btnRtsReset.isVisible = type == ConnectionType.USB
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

    /**
     * Пояснение по кнопке «Беспроводная связь»: что доступно по Wi-Fi/BLE
     * и почему первичное программирование остаётся за USB.
     */
    private fun showWirelessDialog() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Беспроводная связь")
            .setMessage(
                "Через Wi-Fi или Bluetooth доступны монитор/отладка платы, тест связи и прошивка " +
                    "образов приложений (.img) по протоколу WWB.\n\n" +
                    "Требуется плата с прошивкой беспроводного моста (firmware/w80x_wireless_bridge из " +
                    "репозитория приложения) и OTA-совместимой таблицей разделов; протокол описан " +
                    "в docs/wwb-protocol.md. Wi-Fi: введите адрес платы (по умолчанию 192.168.4.1:3333). " +
                    "Bluetooth медленнее Wi-Fi.\n\n" +
                    "Первичное программирование (загрузчик SDK и таблица разделов) и полное стирание " +
                    "выполняются только по USB: ROM-загрузчик W80x принимает данные по UART, а стирание " +
                    "затёрло бы работающий на плате мост. Составные .fls (загрузчик + таблица) — тоже по USB."
            )
            .setPositiveButton("Понятно", null)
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

        // Кнопка дампа оставлена в интерфейсе, но отключена до завершения
        // аппаратной проверки WDMP и включения функции в следующем релизе.
        // во время приёма — отменить (CAN + удаление частичного файла),
        // после терминальной фазы — скрыть строку результата
        card.btnDumpCancel.setOnClickListener {
            if (model.dumpRunning.value == true) model.cancelDump()
            else model.dismissDumpResult()
        }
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
        model.connectionType.observe(this) { t -> renderConnectionType(t) }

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

        model.connState.observe(this) { state ->
            when (state) {
                is ConnState.Connected -> {
                    flash.textConnStatus.text =
                        "Подключено: ${state.target} ${state.detail}".trimEnd()
                    flash.btnConnect.text = getString(R.string.btn_disconnect)
                    mon.textConnInfo.text = "${state.target} ${state.detail}".trimEnd()
                }
                is ConnState.Connecting -> {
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
        val connected = model.connectionReady()
        val running = model.flashRunning.value == true
        val dumping = model.dumpRunning.value == true
        val usbSelected = model.connectionType.value == ConnectionType.USB
        val flash = binding.screenFlash
        val mon = binding.screenMonitor

        // во время прошивания или приёма дампа операции исключают друг друга;
        // при беспроводном типе USB-строки недоступны (кнопка «Подключить»
        // активна, когда введён адрес Wi-Fi / выбрано BLE-устройство или
        // соединение уже живо)
        flash.btnFlash.isEnabled = connected && !running && !dumping && model.selectedFile.value != null
        flash.btnTest.isEnabled = connected && !running && !dumping
        flash.btnFullErase.isEnabled = connected && !running && !dumping
        flash.btnConnect.isEnabled = when (model.connectionType.value ?: ConnectionType.USB) {
            ConnectionType.WIFI -> !running && !dumping &&
                    (connected || !flash.editWifiHost.text.isNullOrBlank())
            ConnectionType.BLUETOOTH -> !running && !dumping &&
                    (connected || model.bleDeviceAddress.isNotEmpty())
            else -> !running && !dumping && (usbSelected || connected)
        }
        flash.btnPickFile.isEnabled = !running && !dumping
        flash.btnLoadDemoFirmware.isEnabled = !running && !dumping
        flash.btnWriteSecboot.isEnabled = connected && !running && !dumping
        flash.btnReadFlash.isEnabled = false
        flash.btnWireless.isEnabled = !running && !dumping
        flash.spinnerBoard.isEnabled = !running && !dumping
        flash.spinnerDevices.isEnabled = usbSelected && !running && !dumping
        flash.btnRefreshDevices.isEnabled = usbSelected && !running && !dumping
        flash.spinnerPortBaud.isEnabled = usbSelected && !running && !dumping
        mon.btnSend.isEnabled = connected && !running && !dumping
        mon.btnRtsReset.isEnabled = connected && !running && !dumping && usbSelected
        mon.switchRts.isEnabled = connected && !running && !dumping && usbSelected
        mon.btnDump.isEnabled = false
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
