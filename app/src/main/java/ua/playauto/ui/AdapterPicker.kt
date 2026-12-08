package ua.playauto

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.LinearLayout

internal data class AdapterChoice(val address: String, val name: String, val ble: Boolean, val paired: Boolean) {
    override fun toString() = "$name · ${address.takeLast(5)}\n${if (ble) "BLE" else "Classic"} · ${if (paired) "Сполучено" else "Поблизу"}"
}

internal class AdapterChoices(private val carDevices: Set<String>) {
    private data class Device(val address: String, val name: String, val type: Int, val paired: Boolean)
    private val devices = linkedMapOf<String, Device>()
    val rows get() = devices.values.flatMap { device ->
        when (device.type) {
            BluetoothDevice.DEVICE_TYPE_LE -> listOf(true)
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> listOf(false)
            else -> listOf(false, true) // Dual or unknown: let the driver choose the transport.
        }.map { ble -> AdapterChoice(device.address, device.name, ble, device.paired) }
    }

    fun dropNearby() { devices.values.removeAll { !it.paired } }

    fun add(address: String, name: String?, type: Int, paired: Boolean): Boolean {
        if (carDevices.any { it.equals(address, ignoreCase = true) }) return false
        val prior = devices[address]
        val cleaned = name.orEmpty().replace(address, "", ignoreCase = true).trim()
        val combined = when {
            prior == null || prior.type == BluetoothDevice.DEVICE_TYPE_UNKNOWN -> type
            type == BluetoothDevice.DEVICE_TYPE_UNKNOWN || type == prior.type -> prior.type
            else -> BluetoothDevice.DEVICE_TYPE_DUAL
        }
        val next = Device(address, cleaned.ifEmpty { prior?.name ?: "Пристрій" }, combined, paired || prior?.paired == true)
        if (next == prior) return false
        devices[address] = next
        return true
    }
}

// The single-locale UI uses Ukrainian. choose() checks CONNECT and startScan() checks the scan permission.
@SuppressLint("MissingPermission", "SetTextI18n")
@Suppress("DEPRECATION") // Typed getParcelableExtra is unavailable on Android 10–12.
internal fun MainActivity.chooseElm(scan: Boolean, denied: Boolean, enableAuto: Boolean) {
    app.trace.record("PICKER open scan=$scan denied=$denied")
    adapterPicker?.dismiss()
    val bluetooth = getSystemService(BluetoothManager::class.java)?.adapter
    val settings = app.settings
    val items = AdapterChoices(settings.carDevices)
    val adapter = ArrayAdapter<AdapterChoice>(this, android.R.layout.simple_list_item_1)
    val header = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(18), dp(24), dp(8))
    }
    text(header, "Адаптер ELM327", 19, snow, true)
    space(header, 6)
    val status = text(header, "", 14, mist)
    var selectedAdapter = false
    val dialog = AlertDialog.Builder(this).setCustomTitle(header)
        .setAdapter(adapter) { _, index ->
            adapter.getItem(index)?.takeIf { app.live.value.phase == Phase.IDLE }?.let { choice ->
                app.trace.record("PICKER selected transport=${if (choice.ble) "BLE" else "Classic"} paired=${choice.paired}")
                app.configure(app.settings.copy(elm = choice.address, elmName = "${choice.name} · ${choice.address.takeLast(5)}",
                    elmBle = choice.ble, auto = enableAuto || app.settings.auto))
                selectedAdapter = true
            }
        }.setNegativeButton("Закрити", null).setNeutralButton("Шукати поблизу", null).apply {
            if (settings.elm.isNotEmpty()) setPositiveButton("Прибрати") { _, _ ->
                if (app.live.value.phase == Phase.IDLE) {
                    app.configure(app.settings.copy(elm = "", elmName = "", elmBle = false, auto = false))
                    show(Tab.SETTINGS)
                }
            }
        }.create()
    adapterPicker = dialog
    val handler = Handler(Looper.getMainLooper())
    var registered = false
    var ownsDiscovery = false
    var receiver: BroadcastReceiver? = null
    var leScanner: BluetoothLeScanner? = null
    var leCallback: ScanCallback? = null
    fun stopLe() {
        val callback = leCallback ?: return
        leCallback = null
        try { leScanner?.stopScan(callback) } catch (_: SecurityException) { } catch (_: IllegalStateException) { }
        leScanner = null
    }
    fun stop() {
        stopLe()
        handler.removeCallbacksAndMessages(null)
        if (registered) {
            unregisterReceiver(receiver)
            registered = false
        }
        if (ownsDiscovery) {
            try { bluetooth?.cancelDiscovery() } catch (_: SecurityException) { }
            ownsDiscovery = false
        }
    }
    dialog.setOnDismissListener {
        stop()
        if (adapterPicker === dialog) adapterPicker = null
        if (selectedAdapter) {
            if (!app.settings.auto) app.start("test")
            show(Tab.STATUS)
        }
    }
    dialog.show()

    fun openSettings(intent: Intent) {
        dialog.dismiss()
        launchSettings(intent)
    }
    val search = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
    fun addDevice(device: BluetoothDevice, advertisedName: String? = null, fromLe: Boolean = false): Boolean {
        val name = advertisedName ?: device.name
        val paired = device.bondState == BluetoothDevice.BOND_BONDED
        val changed = items.add(device.address, name, device.type, paired)
        val learnedLe = fromLe && items.add(device.address, name, BluetoothDevice.DEVICE_TYPE_LE, paired)
        return changed || learnedLe
    }
    fun render() {
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.addAll(items.rows)
        adapter.notifyDataSetChanged()
    }
    fun finishScan(message: String) {
        stop()
        app.trace.record("SCAN finished rows=${adapter.count} $message")
        status.text = message
        search.isEnabled = true
    }
    val scanPermission = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
        else Manifest.permission.ACCESS_FINE_LOCATION
    fun startClassic(bleFailed: Boolean) {
        app.trace.record("SCAN classic start bleFailed=$bleFailed")
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!registered) return
                try {
                    when (intent.action) {
                        BluetoothDevice.ACTION_FOUND -> {
                            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                            if (addDevice(device, intent.getStringExtra(BluetoothDevice.EXTRA_NAME))) render()
                        }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> finishScan(if (adapter.isEmpty)
                            "Пристроїв не знайдено. Перевірте живлення адаптера й від’єднайте Car Scanner."
                            else "Пошук завершено. Виберіть свій адаптер і тип з’єднання.")
                    }
                } catch (_: SecurityException) { finishScan("Дозвіл Bluetooth відкликано.") }
            }
        }
        try {
            val filter = IntentFilter(BluetoothDevice.ACTION_FOUND).apply {
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            }
            // Both actions are protected system broadcasts from the Bluetooth service.
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else registerReceiver(receiver, filter)
            registered = true
            if (bluetooth?.isDiscovering != true) {
                ownsDiscovery = bluetooth?.startDiscovery() == true
                if (!ownsDiscovery) {
                    finishScan("Не вдалося почати пошук. Перевірте Bluetooth і повторіть спробу.")
                    return
                }
            }
            search.isEnabled = false
            status.text = if (bleFailed) "Окремий пошук BLE недоступний. Триває системний пошук Bluetooth…"
                else "Шукаємо Classic поблизу… Знайдені BLE вже можна вибирати."
            handler.postDelayed({ finishScan("Час пошуку вичерпано. Виберіть пристрій або повторіть пошук.") }, 25_000)
        } catch (_: SecurityException) { finishScan("Для пошуку потрібен дозвіл Bluetooth.") }
    }
    fun startScan() {
        if (checkSelfPermission(scanPermission) != PackageManager.PERMISSION_GRANTED) {
            app.trace.record("SCAN waiting for permission")
            dialog.dismiss()
            requestPermissions(arrayOf(scanPermission), if (enableAuto) SCAN_AUTO_ELM else SCAN_ELM)
            return
        }
        if (Build.VERSION.SDK_INT <= 30 && getSystemService(LocationManager::class.java)?.isLocationEnabled != true) {
            app.trace.record("SCAN location disabled")
            status.text = "Для пошуку на Android 10–11 увімкніть геолокацію телефона. PlayAuto не записує місцеположення."
            search.text = "Геолокація"
            search.setOnClickListener { openSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            return
        }
        app.trace.record("SCAN BLE start")
        items.dropNearby()
        render()
        search.isEnabled = false
        status.text = "Шукаємо BLE поблизу… Далі перевіримо Classic."
        // Some connectable peripherals advertise without the flags required for general discovery.
        // Scan LE without name/UUID filters before starting the system Classic inquiry.
        fun next(failed: Boolean) {
            handler.removeCallbacksAndMessages(null)
            stopLe()
            if (dialog.isShowing) startClassic(failed)
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (leCallback !== this || !dialog.isShowing || !result.isConnectable) return
                try {
                    if (addDevice(result.device, result.scanRecord?.deviceName, fromLe = true)) render()
                } catch (_: SecurityException) { finishScan("Дозвіл Bluetooth відкликано.") }
            }
            override fun onScanFailed(errorCode: Int) {
                app.trace.record("SCAN BLE error=$errorCode")
                if (leCallback === this) next(true)
            }
        }
        try {
            leScanner = bluetooth?.bluetoothLeScanner
            if (leScanner == null) { next(true); return }
            leCallback = callback
            val options = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            leScanner?.startScan(null, options, callback)
            handler.postDelayed({ next(false) }, 7_000)
        } catch (_: SecurityException) { next(true) } catch (_: IllegalStateException) { next(true) }
    }
    try {
        if (bluetooth?.isEnabled != true) {
            app.trace.record("PICKER bluetooth disabled")
            status.text = "Увімкніть Bluetooth на телефоні."
            search.text = "Bluetooth"
            search.setOnClickListener { openSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            return
        }
        bluetooth.bondedDevices.sortedBy { it.name }.forEach { addDevice(it) }
        render()
        app.trace.record("PICKER paired choices=${adapter.count}")
        status.text = if (adapter.isEmpty) "Сполучених адаптерів немає. Натисніть «Шукати поблизу»."
            else "Сполучені пристрої. Якщо адаптера немає у списку, натисніть «Шукати поблизу»."
        search.setOnClickListener { startScan() }
        if (denied) {
            status.text = if (Build.VERSION.SDK_INT >= 31) "Для пошуку дозвольте пристрої поблизу. Сполучені пристрої залишаються доступними."
                else "Для пошуку дозвольте доступ до місцеположення. Сполучені пристрої залишаються доступними."
            if (!shouldShowRequestPermissionRationale(scanPermission)) {
                search.text = "Дозволи"
                search.setOnClickListener {
                    openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        } else if (scan) startScan()
    } catch (_: SecurityException) {
        dialog.dismiss()
        info("Дозвіл Bluetooth відкликано", "Повторно відкрийте вибір адаптера та надайте доступ до Bluetooth.")
    }
}
