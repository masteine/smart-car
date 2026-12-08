package ua.playauto

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.view.View
import android.widget.Switch
import kotlinx.coroutines.launch

private const val PICK_ELM = 1
private const val PICK_CAR = 2
private const val NOTIFICATIONS = 3
private const val PICK_AUTO_ELM = 4
internal const val SCAN_ELM = 5
internal const val SCAN_AUTO_ELM = 6

internal fun MainActivity.bluetoothAllowed() =
    Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

internal fun MainActivity.settingsPage() {
    heading("Налаштування")
    if (BuildConfig.DEMO) {
        text(page, "Демо працює без автомобіля. Усі показники змодельовані та зберігаються окремо від реальних поїздок.", color = mist)
        button(page, "До симуляції", true) { show(Tab.STATUS) }
        profileDataSection()
        return
    }
    val settings = app.settings
    val busy = text(page, "", 14, mist)
    val controls = mutableListOf<View>()
    section("Адаптер ELM327")
    text(page, "Увімкніть адаптер і від’єднайте від нього Car Scanner. Виберіть ELM зі списку або натисніть «Шукати поблизу». Після вибору PlayAuto перевірить читання. Для Classic телефон може попросити сполучення.", 14, mist)
    val selected = settings.elm.isNotEmpty()
    controls += button(page, when {
        !bluetoothAllowed() -> "Дозволити доступ до Bluetooth"
        selected -> settings.elmName + (if (settings.elmBle) " · BLE" else " · Classic") + "  ›"
        else -> "Вибрати адаптер"
    }, !selected) { choose(PICK_ELM) }
    if (selected && bluetoothAllowed()) {
        controls += button(page, "Перевірити читання", true) {
            app.start("test")
            show(Tab.STATUS)
        }
    }

    section("Автозапис")
    @SuppressLint("SetTextI18n") // The single-locale UI is Ukrainian throughout.
    val switch = Switch(this).apply {
        text = "Підключати автоматично"
        textSize = 16f
        setTextColor(snow)
        minimumHeight = dp(54)
        isChecked = settings.auto
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(mint, mist))
        setOnCheckedChangeListener { _, enabled ->
            if (enabled && (!selected || !bluetoothAllowed())) {
                show(Tab.SETTINGS)
                choose(PICK_AUTO_ELM)
                return@setOnCheckedChangeListener
            }
            app.configure(app.settings.copy(auto = enabled))
            show(Tab.SETTINGS)
        }
    }
    page.addView(switch, -1, -2)
    controls += switch
    text(page, "Коли Android Auto підключено, PlayAuto з’єднується з вибраним ELM327 і починає запис після першого виміру.", 14, mist)
    if (Build.VERSION.SDK_INT <= 30) {
        text(page, "Для запуску у фоні один раз виберіть сполучену магнітолу для USB і CarlinKit для бездротового підключення. Можна вибрати обидва пристрої.", 14, mist)
        val carDevices = if (settings.carDevices.isEmpty()) "Вибрати пристрої авто"
            else "Пристрої авто (${settings.carDevices.size})"
        controls += button(page, "$carDevices  ›") { choose(PICK_CAR) }
    } else {
        text(page, "На Android 12 і новіших PlayAuto має бути відкритий для початку автозапису.", 14, amber)
    }

    section("Сповіщення")
    val notifications = getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    text(page, if (notifications) "Сповіщення дозволені. Під час запису доступна дія «Зупинити»."
        else "Сповіщення вимкнені. Щоб зупиняти запис зі сповіщення, дозвольте їх.", 14, mist)
    button(page, if (notifications) "Керувати сповіщеннями" else "Дозволити сповіщення") {
        if (Build.VERSION.SDK_INT >= 33 && !notifications) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
        } else {
            launchSettings(Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName))
        }
    }
    section("Діагностика")
    text(page, "Журнали підключень зберігаються на телефоні до 7 днів. Збережіть TXT-файл, щоб залишити копію потрібної спроби.", 14, mist)
    button(page, "Журнал підключень") {
        AlertDialog.Builder(this).setTitle("Останні події").setMessage(app.journal().ifBlank { "Подій поки немає." })
            .setPositiveButton("Гаразд", null).setNeutralButton("Детальніше") { _, _ ->
                scope.launch {
                    val detail = try {
                        app.trace.snapshot().takeLast(12_000).trimEnd().lines().asReversed()
                            .joinToString("\n").ifBlank { "Подій поки немає." }
                    } catch (_: java.io.IOException) {
                        "Не вдалося прочитати журнал."
                    }
                    info("Останні записи обміну", detail)
                }
            }.show()
    }
    button(page, "Зберегти детальний журнал") { chooseTraceFile() }
    profileDataSection()
    update = { state ->
        val idle = state.phase == Phase.IDLE
        if (!idle) adapterPicker?.dismiss()
        busy.text = if (idle) "Налаштовуйте PlayAuto лише на стоянці." else "Зупиніть сеанс, щоб змінити пристрої або режим запису."
        controls.forEach { it.isEnabled = idle; it.alpha = if (idle) 1f else 0.55f }
    }
}

internal fun MainActivity.launchSettings(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        info("Налаштування недоступні", "Відкрийте налаштування телефона вручну.")
    }
}

internal fun MainActivity.permissionResult(code: Int, results: IntArray) {
    if (code !in PICK_ELM..SCAN_AUTO_ELM) return
    show(Tab.SETTINGS)
    val granted = results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }
    if (!BuildConfig.DEMO) app.trace.record("PERMISSION request=$code granted=$granted")
    if (code == SCAN_ELM || code == SCAN_AUTO_ELM) {
        if (app.live.value.phase == Phase.IDLE && bluetoothAllowed()) {
            chooseElm(scan = granted, denied = !granted, enableAuto = code == SCAN_AUTO_ELM)
        }
        return
    }
    if (granted) {
        if (code != NOTIFICATIONS) choose(code)
        return
    }
    val message = if (code == NOTIFICATIONS) "Запис можна зупинити на екрані «Стан». Щоб бачити сповіщення, увімкніть їх у налаштуваннях PlayAuto."
        else "Для з’єднання з адаптером надайте PlayAuto доступ до пристроїв поблизу в налаштуваннях дозволів."
    AlertDialog.Builder(this).setTitle("Доступ не надано").setMessage(message)
        .setNegativeButton("Пізніше", null)
        .setPositiveButton("Налаштування") { _, _ ->
            launchSettings(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }.show()
}

@SuppressLint("MissingPermission") // bluetoothAllowed checks CONNECT, handle revocation during enumeration.
private fun MainActivity.choose(kind: Int) {
    if (app.live.value.phase != Phase.IDLE) return
    if (!bluetoothAllowed()) {
        requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), kind)
        return
    }
    val settings = app.settings
    if (kind == PICK_ELM || kind == PICK_AUTO_ELM) {
        if (kind == PICK_AUTO_ELM && settings.elm.isNotEmpty()) {
            app.configure(settings.copy(auto = true))
            show(Tab.SETTINGS)
        } else {
            chooseElm(scan = kind == PICK_AUTO_ELM, denied = false, enableAuto = kind == PICK_AUTO_ELM)
        }
        return
    }
    val picker = AlertDialog.Builder(this)
        .setTitle("Пристрої автомобіля")
        .setNegativeButton("Скасувати", null)
        .setNeutralButton("Bluetooth") { _, _ -> launchSettings(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS)) }
    try {
        val bluetooth = getSystemService(BluetoothManager::class.java)?.adapter
        if (bluetooth?.isEnabled != true) {
            picker.setMessage("Увімкніть Bluetooth на телефоні та сполучіть пристрій.").show()
            return
        }
        val devices = bluetooth.bondedDevices.filterNot { it.address.equals(settings.elm, ignoreCase = true) }.map {
            val name = it.name.orEmpty().replace(it.address, "", ignoreCase = true).trim().ifBlank { "Пристрій" }
            it.address to "$name · ${it.address.takeLast(5)}"
        }.sortedBy { it.second }
        if (devices.isEmpty()) {
            picker.setMessage("Немає доступних сполучених пристроїв. Для авто й ELM327 виберіть різні пристрої.")
        } else {
            val checked = BooleanArray(devices.size) { devices[it].first in settings.carDevices }
            picker.setMultiChoiceItems(devices.map { it.second }.toTypedArray(), checked) { _, index, selected ->
                checked[index] = selected
            }.setPositiveButton("Зберегти") { _, _ ->
                val selected = devices.filterIndexed { index, _ -> checked[index] }.map { it.first }.toSet()
                app.configure(app.settings.copy(carDevices = selected))
                show(Tab.SETTINGS)
            }
        }
        picker.show()
    } catch (_: SecurityException) {
        permissionResult(kind, intArrayOf(PackageManager.PERMISSION_DENIED))
    }
}
