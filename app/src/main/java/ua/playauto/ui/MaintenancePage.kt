package ua.playauto

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.DigitsKeyListener
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal const val REMINDER_PERMISSION = 1004

private fun maintenanceAmount(minor: Long, currency: String): String =
    NumberFormat.getNumberInstance(ukrainian).apply {
        minimumFractionDigits = Fuel.currencyScale(currency)
        maximumFractionDigits = Fuel.currencyScale(currency)
        roundingMode = RoundingMode.HALF_UP
    }.format(Fuel.major(BigDecimal.valueOf(minor), currency)) + " $currency"

private fun fixed(value: Long?, scale: Int): String =
    value?.let { BigDecimal.valueOf(it, scale).stripTrailingZeros().toPlainString() }.orEmpty()

internal fun MainActivity.maintenanceActions(parent: LinearLayout, zone: ZoneId, records: List<MaintenanceRecord>, readings: List<OdometerReading>) {
    button(parent, "Додати запис ТО", true) { maintenance.open(zone) }
    button(parent, "Журнал ТО (${records.size})") {
        showMaintenanceHistory(zone, records)
    }
    button(parent, "Додати план ТО", true) { editReminder(zone, readings) }
}

internal fun MainActivity.maintenanceSection(parent: LinearLayout, zone: ZoneId, records: List<MaintenanceRecord>,
                                              reminderPlans: List<ReminderPlan>, readings: List<OdometerReading>) {
    mileageSection(parent, "Нагадування про ТО")
    if (records.isEmpty()) text(parent, "Записів ТО ще немає. Обліковуйте роботи, запчастини та документи.", 15, mist)
    if (!app.reminderPermissionGranted()) {
        text(parent, "Сповіщення вимкнені. Статуси планів залишаються доступними тут.", 14, amber)
        button(parent, "Дозволити нагадування") { requestReminderNotifications() }
        if (Build.VERSION.SDK_INT >= 33) button(parent, "Налаштування сповіщень") { reminderNotificationSettings() }
    }
    if (reminderPlans.isEmpty()) text(parent, "Немає запланованих робіт.", 15, mist)
    val today = LocalDate.now(zone)
    val meters = ReminderRules.latestMeters(readings)
    reminderPlans.forEach { plan ->
        space(parent, 12)
        text(parent, plan.title, 18, snow, true)
        val status = ReminderRules.status(plan, today, meters)
        text(parent, status.label, 15, if (status == ReminderStatus.OK) mint else amber, true)
        val target = plan.dueEpochDay?.let { LocalDate.ofEpochDay(it).toString() }
            ?: plan.dueMeters?.let { kilometers(BigDecimal.valueOf(it)) }.orEmpty()
        val interval = plan.intervalDays?.let { "$it дн." }
            ?: plan.intervalMeters?.let { kilometers(BigDecimal.valueOf(it)) }.orEmpty()
        text(parent, "Наступний термін: $target · Інтервал: $interval", 14, mist)
        if (plan.dueMeters != null) text(parent, "Фактичний одометр: ${meters?.let { kilometers(BigDecimal.valueOf(it)) } ?: "Немає даних"}", 14, mist)
        button(parent, "Позначити виконаним") { finishReminder(plan) }
        val actions = row(parent)
        button(column(actions, 1f), "Редагувати план") { editReminder(zone, readings, plan) }
        actions.addView(View(this), dp(6), 1)
        button(column(actions, 1f), "Видалити план") { deleteReminder(plan) }.setTextColor(amber)
        space(parent, 12)
        divider(parent)
    }
}

private fun MainActivity.requestReminderNotifications() {
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REMINDER_PERMISSION)
    } else {
        reminderNotificationSettings()
    }
}

private fun MainActivity.reminderNotificationSettings() =
    launchSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))

private fun MainActivity.showMaintenanceHistory(zone: ZoneId, records: List<MaintenanceRecord>) {
    val form = formContent()
    val scroll = formScroll(form)
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Журнал ТО")
        .setView(scroll).setPositiveButton("Закрити", null).show())
    if (records.isEmpty()) text(form, "Поки немає записів.", 15, mist)
    fun append(from: Int) {
        val end = minOf(from + 20, records.size)
        for (index in from until end) {
            val record = records[index]
            val entry = record.entry
            space(form, 12)
            text(form, entry.title, 19, snow, true)
            text(form, "${LocalDate.ofEpochDay(entry.performedEpochDay)} · ${entry.category.label} · ${kilometers(BigDecimal.valueOf(entry.odometerMeters))}", 14, mist)
            if (entry.station.isNotBlank()) text(form, "СТО: ${entry.station}", 14, mist)
            record.parts.forEach { part ->
                summaryRow(form, listOf(part.name, part.manufacturer).filter { it.isNotBlank() }.joinToString(" · "),
                    maintenanceAmount(part.costMinor, entry.currency))
            }
            summaryRow(form, "Робота", maintenanceAmount(entry.laborMinor, entry.currency))
            summaryRow(form, "Загалом", maintenanceAmount(entry.totalMinor, entry.currency))
            if (entry.comment.isNotBlank()) text(form, entry.comment, 14, mist)
            record.attachments.forEachIndexed { order, attachment ->
                button(form, "Переглянути вкладення ${order + 1} · ${attachmentKind(attachment.mimeType)}") { maintenance.preview(attachment.id) }
            }
            button(form, "Редагувати запис ТО") {
                dialog.dismiss(); if (mileageDialog == dialog) mileageDialog = null
                maintenance.open(zone, record)
            }
            button(form, "Видалити запис ТО") { dialog.dismiss(); confirmDeleteMaintenance(record) }.setTextColor(amber)
            space(form, 12); divider(form)
        }
        if (end < records.size) {
            val more = column(form)
            button(more, "Показати ще записи ТО") { form.removeView(more); append(end) }
        }
    }
    append(0)
}

private fun attachmentKind(type: String) = if (type == "application/pdf") "PDF" else "фото"

private fun MainActivity.maintenanceNumber(parent: LinearLayout, label: String, value: String, integer: Boolean = false): EditText =
    field(parent, label, value, InputType.TYPE_CLASS_NUMBER or if (integer) 0 else InputType.TYPE_NUMBER_FLAG_DECIMAL).apply {
        keyListener = DigitsKeyListener.getInstance(if (integer) "0123456789" else "0123456789,.")
    }

internal fun MainActivity.selectField(parent: LinearLayout, label: String, choices: List<String>, selected: Int): Spinner {
    text(parent, label, 13, mist)
    return Spinner(this).apply {
        contentDescription = label
        adapter = ArrayAdapter(this@selectField, android.R.layout.simple_spinner_item, choices).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        minimumHeight = dp(48)
        setSelection(selected.coerceIn(0, choices.lastIndex))
        parent.addView(this, -1, -2)
        space(parent, 8)
    }
}

private fun EditText.watch(onChange: () -> Unit) = addTextChangedListener(object : TextWatcher {
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = onChange()
    override fun afterTextChanged(s: Editable?) = Unit
})

internal fun Spinner.onChoice(onChange: () -> Unit) {
    onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onChange()
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }
}

@SuppressLint("SetTextI18n") // Ukrainian labels and computed exact local amounts.
internal fun MainActivity.editMaintenance(zone: ZoneId, record: MaintenanceRecord?, initial: MaintenanceSession) {
    var session = initial
    val entry = record?.entry
    val form = formContent()
    val initialScale = Fuel.currencyScale(entry?.currency ?: "UAH")
    fun value(key: String, fallback: String) = session.fields[key] ?: fallback
    val date = field(form, "Дата (РРРР-ММ-ДД)", value("date", entry?.let { LocalDate.ofEpochDay(it.performedEpochDay).toString() } ?: LocalDate.now(zone).toString()))
    val odometer = maintenanceNumber(form, "Пробіг ТО, км", value("odometer", fixed(entry?.odometerMeters, 3)))
    text(form, "Історичний пробіг цієї роботи. Не змінює журнал одометра.", 13, mist)
    val categories = MaintenanceCategory.entries
    val selected = runCatching { MaintenanceCategory.valueOf(value("category", entry?.category?.name ?: MaintenanceCategory.OIL_FILTERS.name)) }
        .getOrDefault(MaintenanceCategory.OIL_FILTERS)
    val category = selectField(form, "Категорія ТО", categories.map { it.label }, categories.indexOf(selected))
    val title = field(form, "Назва роботи", value("title", entry?.title.orEmpty()))
    val currency = field(form, "Валюта (ISO 4217)", value("currency", entry?.currency ?: "UAH"))
    text(form, "Усі позиції в одній валюті. Зміна коду не конвертує введені суми.", 13, mist)
    val labor = maintenanceNumber(form, "Вартість роботи", value("labor", fixed(entry?.laborMinor ?: 0, initialScale)))
    val station = field(form, "СТО", value("station", entry?.station.orEmpty()))
    val comment = field(form, "Коментар", value("comment", entry?.comment.orEmpty())).apply {
        setSingleLine(false)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        minLines = 2
    }
    val inputs = mapOf("date" to date, "odometer" to odometer, "title" to title, "currency" to currency,
        "labor" to labor, "station" to station, "comment" to comment)
    text(form, "Запчастини", 19, snow, true)
    val parts = column(form)
    data class PartInputs(val root: LinearLayout, val name: EditText, val maker: EditText, val cost: EditText)
    val partInputs = mutableListOf<PartInputs>()

    fun capture() = maintenance.current(session).copy(fields = inputs.mapValues { it.value.text.toString() } +
        ("category" to categories[category.selectedItemPosition.coerceAtLeast(0)].name), parts = partInputs.map {
        mapOf("name" to it.name.text.toString(), "maker" to it.maker.text.toString(), "cost" to it.cost.text.toString())
    })
    val total = text(form, "", 18, mint, true)
    fun currentCurrency() = currency.text.toString().trim().uppercase(Locale.ROOT)
    fun refresh() {
        session = capture()
        maintenance.update(session)
        total.text = runCatching {
            val code = currentCurrency(); val scale = Fuel.currencyScale(code)
            val amounts = partInputs.map { Fuel.parseFixed(it.cost.text.toString(), scale) } + Fuel.parseFixed(labor.text.toString(), scale)
            "Загалом: ${maintenanceAmount(amounts.fold(0L, Math::addExact), code)}"
        }.getOrDefault("Загалом: перевірте суми та валюту")
    }
    fun addPart(state: Map<String, String>) {
        val row = column(parts)
        val name = field(row, "Назва запчастини", state["name"].orEmpty())
        val maker = field(row, "Виробник запчастини", state["maker"].orEmpty())
        val cost = maintenanceNumber(row, "Вартість запчастини", state["cost"] ?: "0")
        val item = PartInputs(row, name, maker, cost)
        partInputs += item
        button(row, "Прибрати запчастину") { partInputs.remove(item); parts.removeView(row); refresh() }
        divider(row)
        listOf(name, maker, cost).forEach { it.watch(::refresh) }
    }
    val initialParts = if (session.fields.isNotEmpty()) session.parts else record?.parts?.map {
        mapOf("name" to it.name, "maker" to it.manufacturer, "cost" to fixed(it.costMinor, initialScale))
    }.orEmpty()
    initialParts.forEach(::addPart)
    button(form, "Додати запчастину") { addPart(emptyMap()); refresh() }

    text(form, "Вкладення", 19, snow, true)
    val files = column(form)
    val message = text(form, "", 14, amber)
    fun renderAttachments() {
        files.removeAllViews()
        val active = maintenance.current(session)
        val ids = active.existingIds + active.pendingIds
        if (ids.isEmpty()) text(files, "Немає вкладень.", 14, mist)
        ids.forEachIndexed { index, id ->
            val mime = record?.attachments?.find { it.id == id }?.mimeType
            val kind = mime?.let(::attachmentKind) ?: "файл"
            button(files, "Переглянути вкладення ${index + 1} · $kind") { maintenance.preview(id) }
            button(files, "Прибрати вкладення ${index + 1}") {
                session = maintenance.remove(capture(), id); renderAttachments()
            }
        }
        button(files, "Прикріпити фото або документ") { maintenance.pick(capture()) }
    }
    renderAttachments()
    inputs.values.forEach { it.watch(::refresh) }
    category.onChoice(::refresh)
    refresh()
    val scroll = formScroll(form)
    fun error(detail: String) { message.text = detail; scroll.post { scroll.smoothScrollTo(0, message.top) } }
    val dialog = trackMileageDialog(AlertDialog.Builder(this)
        .setTitle(if (entry == null) "Додати запис ТО" else "Редагувати запис ТО")
        .setView(scroll).setNegativeButton("Скасувати") { _, _ -> maintenance.cancel(session) }
        .setOnCancelListener { maintenance.cancel(session) }.setPositiveButton("Зберегти", null).show())
    form.requestFocus()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        message.text = ""
        val code = currentCurrency()
        val draft: MaintenanceEntry
        val details: List<MaintenancePart>
        try {
            val day = requireNotNull(parseDate(date.text.toString())) { "Введіть дійсну дату РРРР-ММ-ДД." }
            require(day.toEpochDay() == entry?.performedEpochDay || day <= LocalDate.now(zone)) {
                "Запис виконаного ТО не може бути з майбутнього."
            }
            val scale = Fuel.currencyScale(code)
            fun number(input: EditText, digits: Int): Long = try { Fuel.parseFixed(input.text.toString(), digits) }
                catch (_: Exception) { throw IllegalArgumentException("Перевірте поле «${input.hint}»: до $digits десяткових знаків.") }
            require(title.text.isNotBlank()) { "Вкажіть назву роботи." }
            draft = MaintenanceEntry(id = entry?.id ?: 0, performedEpochDay = day.toEpochDay(),
                odometerMeters = number(odometer, 3), category = categories[category.selectedItemPosition],
                title = title.text.toString(), laborMinor = number(labor, scale), currency = code,
                station = station.text.toString(), comment = comment.text.toString())
            details = partInputs.map {
                require(it.name.text.isNotBlank()) { "Вкажіть назву кожної запчастини або приберіть порожню позицію." }
                MaintenancePart(name = it.name.text.toString(), manufacturer = it.maker.text.toString(), costMinor = number(it.cost, scale))
            }
        } catch (e: IllegalArgumentException) { error(e.message ?: "Перевірте поля ТО."); return@setOnClickListener }
        val latest = capture()
        dialog.busy(true)
        scope.launch {
            try {
                app.maintenance.save(draft, details, latest.existingIds + latest.pendingIds, expected = record)
                maintenance.committed(latest)
                dialog.dismiss()
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { error(e.message ?: "Перевірте запис ТО."); dialog.busy(false) }
            catch (_: ArithmeticException) { error("Загальна вартість завелика."); dialog.busy(false) }
            catch (_: Exception) { error("Не вдалося зберегти запис ТО. Спробуйте ще раз."); dialog.busy(false) }
        }
    }
}

private fun MainActivity.confirmDeleteMaintenance(record: MaintenanceRecord) {
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Видалити запис ТО?")
        .setMessage("${record.entry.title} та всі його вкладення буде видалено. Журнал одометра не зміниться.")
        .setNegativeButton("Скасувати", null).setPositiveButton("Видалити", null).show())
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        dialog.busy(true)
        scope.launch {
            try { app.maintenance.delete(record.entry.id); dialog.dismiss() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { dialog.setMessage("Не вдалося видалити запис."); dialog.busy(false) }
        }
    }
}

private fun MainActivity.editReminder(zone: ZoneId, readings: List<OdometerReading>, plan: ReminderPlan? = null) {
    val form = formContent()
    val title = field(form, "Назва плану", plan?.title.orEmpty())
    val mode = selectField(form, "Термін ТО", listOf("За датою", "За пробігом"), if (plan?.dueMeters != null) 1 else 0)
    val dateFields = column(form)
    val date = field(dateFields, "Дата наступного ТО", plan?.dueEpochDay?.let { LocalDate.ofEpochDay(it).toString() } ?: LocalDate.now(zone).plusDays(30).toString())
    val days = maintenanceNumber(dateFields, "Інтервал, днів", plan?.intervalDays?.toString() ?: "30", integer = true)
    val distanceFields = column(form)
    val latest = ReminderRules.latestMeters(readings)
    val due = maintenanceNumber(distanceFields, "Одометр наступного ТО, км", fixed(plan?.dueMeters ?: latest?.let { runCatching { Math.addExact(it, 5_000_000L) }.getOrNull() }, 3))
    val interval = maintenanceNumber(distanceFields, "Інтервал, км", fixed(plan?.intervalMeters ?: 5_000_000L, 3))
    text(distanceFields, "Поріг перевіряється за підтвердженим фактичним одометром. Поточний: ${latest?.let { kilometers(BigDecimal.valueOf(it)) } ?: "Немає даних"}", 13, mist)
    fun toggle() {
        dateFields.visibility = if (mode.selectedItemPosition == 0) View.VISIBLE else View.GONE
        distanceFields.visibility = if (mode.selectedItemPosition == 1) View.VISIBLE else View.GONE
    }
    mode.onChoice(::toggle); toggle()
    text(form, "Після позначки виконання наступний термін рахується від фактичної дати або одометра виконання.", 13, mist)
    val message = text(form, "", 14, amber)
    val dialog = trackMileageDialog(AlertDialog.Builder(this)
        .setTitle(if (plan == null) "Додати план ТО" else "Редагувати план ТО").setView(formScroll(form))
        .setNegativeButton("Скасувати", null).setPositiveButton("Зберегти", null).show())
    form.requestFocus()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val draft = try {
            require(title.text.isNotBlank()) { "Вкажіть назву плану." }
            if (mode.selectedItemPosition == 0) {
                val day = requireNotNull(parseDate(date.text.toString())) { "Введіть дійсну дату РРРР-ММ-ДД." }
                val every = Fuel.parseFixed(days.text.toString(), 0)
                require(every > 0) { "Інтервал має бути додатним." }
                ReminderPlan(id = plan?.id ?: 0, title = title.text.toString(), dueEpochDay = day.toEpochDay(), intervalDays = every)
            } else {
                val target = Fuel.parseFixed(due.text.toString(), 3)
                val every = Fuel.parseFixed(interval.text.toString(), 3)
                require(every > 0) { "Інтервал має бути додатним." }
                ReminderPlan(id = plan?.id ?: 0, title = title.text.toString(), dueMeters = target, intervalMeters = every)
            }
        } catch (e: IllegalArgumentException) { message.text = e.message ?: "Перевірте план."; return@setOnClickListener }
        catch (_: ArithmeticException) { message.text = "Значення завелике або має забагато десяткових знаків."; return@setOnClickListener }
        dialog.busy(true)
        scope.launch {
            try { app.reminders.save(draft, expected = plan); dialog.dismiss() }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { message.text = e.message ?: "Перевірте запис."; dialog.busy(false) }
            catch (_: Exception) { message.text = "Не вдалося зберегти план."; dialog.busy(false) }
        }
    }
}

private fun MainActivity.finishReminder(plan: ReminderPlan) {
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Позначити ТО виконаним?")
        .setMessage("Для «${plan.title}» буде встановлено наступний термін від дати або підтвердженого пробігу виконання.")
        .setNegativeButton("Скасувати", null).setPositiveButton("Виконано", null).show())
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        dialog.busy(true)
        scope.launch {
            try { app.reminders.complete(plan.id, expected = plan); dialog.dismiss() }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { dialog.setMessage(e.message ?: "Немає фактичного пробігу."); dialog.busy(false) }
            catch (_: Exception) { dialog.setMessage("Не вдалося оновити план."); dialog.busy(false) }
        }
    }
}

private fun MainActivity.deleteReminder(plan: ReminderPlan) {
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Видалити план ТО?")
        .setMessage(plan.title).setNegativeButton("Скасувати", null).setPositiveButton("Видалити", null).show())
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        dialog.busy(true)
        scope.launch {
            try { app.reminders.delete(plan.id); dialog.dismiss() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { dialog.setMessage("Не вдалося видалити план."); dialog.busy(false) }
        }
    }
}
