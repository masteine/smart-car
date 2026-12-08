package ua.playauto

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.text.InputType
import android.text.method.DigitsKeyListener
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

private val readingDate = DateTimeFormatter.ofPattern("dd.MM.uuuu · HH:mm:ss XXX", ukrainian)
private val readingTime = DateTimeFormatter.ofPattern("HH:mm:ss", ukrainian)

internal fun MainActivity.mileagePage() {
    heading("Статистика")
    val body = column(page)
    text(body, "Завантаження журналу…", color = mist)

    scope.launch {
        try {
            combine(app.mileage.vehicle(), app.mileage.readings(), app.fuel.entries(),
                app.maintenance.entries(), app.reminders.plans()) { vehicle, readings, entries, maintenance, reminders ->
                StatisticsData(vehicle, readings, entries, maintenance, reminders)
            }.combine(app.repo.closedMetrics()) { data, trips -> data to trips }
                .combine(app.goals.goals()) { (data, trips), goals -> Triple(data, trips, goals) }
                .collectLatest { (data, trips, goals) ->
                    val (vehicle, readings, entries, maintenance, reminders) = data
                    val zone = reportingZone(vehicle.zoneId)
                    val today = LocalDate.now(zone)
                    val filter = statisticsFilter
                    val customRange = mileageRange
                    val (analytics, snapshot) = withContext(Dispatchers.Default) {
                        val model = VehicleAnalytics(zone, today, readings, entries, maintenance.map { it.entry }, trips)
                        model to model.snapshot(model.range(filter, customRange))
                    }
                    val report = snapshot.overview
                    val range = snapshot.selected.range
                    body.removeAllViews()
                    text(body, vehicle.name, 18, snow, true)
                    text(body, "Часова зона звітів: ${vehicle.zoneId}", 14, mist)
                    text(body, "Змінити часову зону", 14, mint, true).apply {
                        minimumHeight = dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                        setOnClickListener { chooseMileageZone(vehicle.zoneId) }
                    }
                    space(body, 16)
                    text(body, "Загальний пробіг", 15, mist)
                    text(body, report.latest?.let { kilometers(BigDecimal.valueOf(it.meters)) } ?: "Немає даних", 32, mint, true)
                    report.latest?.let {
                        text(body, "${formatReadingDate(it, zone)} · ${sourceLabel(it.source)}", 14, mist)
                    }
                    button(body, "Додати показник", true) { editReading(zone) }
                    button(body, "Додати заправку", true) { editFuel(zone) }
                    button(body, "Імпортувати чек з фото") { receipts.pickNew() }
                    maintenanceActions(body, zone, maintenance, readings)

                    mileageSection(body, "Звіт за період")
                    statisticsFilters(body, range, today)
                    button(body, "Річний фінансовий звіт") { openAnnualReport(analytics, today.year, today.year) }
                    space(body, 14)
                    text(body, "${range.first} — ${range.last} (включно)", 14, mist)
                    if (snapshot.months.any { it.partial }) text(body, "Період містить неповні місяці.", 13, amber)
                    val selectedLabel = when (filter) {
                        StatisticsFilter.CURRENT -> "Пробіг за цей місяць"
                        StatisticsFilter.PREVIOUS -> "Пробіг за минулий місяць"
                        StatisticsFilter.CUSTOM -> "Довільний період"
                        else -> "Пробіг за період"
                    }
                    periodRow(body, selectedLabel, snapshot.selected.mileage)
                    tripPeriodRows(body, snapshot.trips)
                    fuelSummaryRows(body, snapshot.selected.fuel)
                    consumptionRows(body, snapshot.consumption)
                    expenseRows(body, snapshot.selected.expenses, snapshot.selected.mileage, snapshot.expensesAverage)
                    goalRows(body, snapshot, goals, today)
                    comparisonRows(body, snapshot.comparison)
                    analyticsCharts(body, snapshot.months, snapshot.selected.expenses)

                    mileageSection(body, "Пробіг за період")
                    periodRow(body, "Поточний місяць", report.currentMonth)
                    periodRow(body, "Поточний рік", report.currentYear)
                    periodRow(body, "Попередній місяць", report.previousMonth)
                    summaryRow(body, "Середній місячний пробіг", report.averageMonthlyMeters?.let(::kilometers) ?: "Немає даних")
                    text(body, "Повних місяців з покриттям: ${report.averageMonthCount}" +
                        if (report.averageEstimated) " · Містить оцінки" else "", 13, mist)

                    mileageSection(body, "Історія заправок")
                    fuelHistory(body, entries, zone)

                    maintenanceSection(body, zone, maintenance, reminders, readings)

                    mileageSection(body, "Історія одометра")
                    if (readings.isEmpty()) {
                        text(body, "Показників поки немає. Два фактичні показники визначають пробіг між ними.", 15, mist)
                    } else {
                        val sorted = readings.sortedWith(compareByDescending<OdometerReading> { it.measuredAtUtc }.thenByDescending { it.id })
                        appendReadings(body, sorted, zone)
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            body.removeAllViews()
            text(body, "Не вдалося прочитати статистику автомобіля.", 16, amber)
            button(body, "Повторити") { show(Tab.MILEAGE) }
        }
    }
}

private data class StatisticsData(val vehicle: Vehicle, val readings: List<OdometerReading>,
                                  val fuel: List<FuelEntry>, val maintenance: List<MaintenanceRecord>,
                                  val reminders: List<ReminderPlan>)

private fun MainActivity.statisticsFilters(body: LinearLayout, range: AnalyticsRange, today: LocalDate) {
    val presets = listOf(StatisticsFilter.CURRENT, StatisticsFilter.PREVIOUS,
        StatisticsFilter.LAST_THREE, StatisticsFilter.LAST_SIX, StatisticsFilter.YEAR, StatisticsFilter.ALL)
    for (pair in presets.chunked(2)) {
        val choices = row(body)
        pair.forEachIndexed { index, filter ->
            if (index > 0) choices.addView(View(this), dp(6), 1)
            button(column(choices, 1f), filter.label, statisticsFilter == filter) {
                statisticsFilter = filter
                show(Tab.MILEAGE)
            }
        }
    }
    button(body, StatisticsFilter.CUSTOM.label, statisticsFilter == StatisticsFilter.CUSTOM) {
        chooseMileageRange(range.first to range.last, today) { selected ->
            mileageRange = selected
            statisticsFilter = StatisticsFilter.CUSTOM
            show(Tab.MILEAGE)
        }
    }
}

private fun MainActivity.openAnnualReport(analytics: VehicleAnalytics, year: Int, latestYear: Int) {
    scope.launch {
        try {
            val report = withContext(Dispatchers.Default) { analytics.annual(year) }
            if (mileageDialog != null) return@launch
            val navigate: (Int) -> Unit = { openAnnualReport(analytics, it, latestYear) }
            showAnnualReport(report, { if (year > 1) navigate(year - 1) },
                if (year < latestYear) ({ navigate(year + 1) }) else null,
                selectYear = navigate, latestYear = latestYear)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            android.widget.Toast.makeText(this@openAnnualReport, "Не вдалося відкрити річний звіт.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

private fun MainActivity.expenseRows(parent: LinearLayout, expenses: List<ExpenseCurrency>, mileage: MileagePeriod,
                                     averages: List<ExpenseAverage>) {
    mileageSection(parent, "Витрати на автомобіль")
    if (expenses.isEmpty()) {
        summaryRow(parent, "Витрати на обслуговування", "Немає даних")
        summaryRow(parent, "Загальні витрати", "Немає даних")
        summaryRow(parent, "Вартість кілометра", "Немає даних")
    }
    for (item in expenses) {
        val currency = item.currency
        summaryRow(parent, "Обслуговування · $currency", item.maintenanceMinor?.let { amount(it, currency) } ?: "Немає записів")
        summaryRow(parent, "Загальні витрати · $currency", amount(item.totalMinor, currency))
        summaryRow(parent, "Вартість кілометра · $currency",
            item.perKilometer?.let { perKilometer(it, currency) } ?: "Немає даних")
        if (item.perKilometer != null && mileage.estimated) text(parent, "Пробіг містить оцінки.", 13, amber)
        if (item.perKilometer == null) text(parent, "Потрібен додатний пробіг з повним покриттям періоду.", 13, amber)
    }
    if (averages.isEmpty()) summaryRow(parent, "Середні місячні витрати", "Немає повних місяців з історією")
    for (average in averages) {
        summaryRow(parent, "Середні місячні витрати · ${average.currency}", amount(average.totalMinor, average.currency))
        text(parent, "${average.firstMonth} — ${average.lastMonth} · місяців: ${average.months}", 13, mist)
    }
}

private fun MainActivity.consumptionRows(parent: LinearLayout, consumption: FuelConsumption) {
    val rate = consumption.litersPer100Km
    summaryRow(parent, "Фактична витрата пального", rate?.let { "${decimal(it, 2)} л/100 км" } ?: "Немає даних")
    if (rate == null) {
        text(parent, "Потрібен повний цикл у межах періоду з підтвердженим одометром на обох заправках.", 13, mist)
    } else {
        val time = if (consumption.periodMillis > 0)
            BigDecimal.valueOf(consumption.coveredMillis).movePointRight(2)
                .divide(BigDecimal.valueOf(consumption.periodMillis), 2, RoundingMode.HALF_UP)
        else BigDecimal.ZERO
        text(parent, "Повні цикли: ${consumption.cycles} · ${kilometers(consumption.distanceMeters)} · ${decimal(time, 2)}% часу періоду",
            13, mist)
        text(parent, "Оцінка припускає, що всі заправки в циклі внесено.", 13, mist)
    }
    if (consumption.purchases > 0) {
        text(parent, "Заправок у розрахунку: ${consumption.countedPurchases} із ${consumption.purchases}. " +
            "Початкову заправку циклу не включено до витрати.", 13, mist)
    }
    if (consumption.unclosedPurchases > 0) text(parent,
        "Заправок без кінцевого повного бака: ${consumption.unclosedPurchases}.", 13, amber)
    if (consumption.crossingCycles > 0) text(parent,
        "Циклів за межами вибраного періоду: ${consumption.crossingCycles}.", 13, amber)
    if (consumption.rejectedCycles > 0) text(parent,
        "Циклів із непідтвердженими або суперечливими даними: ${consumption.rejectedCycles}.", 13, amber)
}

private fun MainActivity.comparisonRows(parent: LinearLayout, comparison: ComparableMonths?) {
    mileageSection(parent, "Порівняння місяців за однакові дні")
    if (comparison == null) {
        text(parent, "У поточному місяці ще немає завершених днів.", 13, mist)
        return
    }
    val (current, prior) = comparison
    text(parent, "${current.range.first} — ${current.range.last} / ${prior.range.first} — ${prior.range.last}", 13, mist)
    fun MileagePeriod.coveredMeters() = meters.takeIf { fullyCovered }
    fun signed(value: BigDecimal, format: (BigDecimal) -> String) =
        (if (value.signum() > 0) "+" else "") + format(value)
    val currentMeters = current.mileage.coveredMeters()
    val priorMeters = prior.mileage.coveredMeters()
    val delta = if (currentMeters != null && priorMeters != null) signed(currentMeters - priorMeters, ::kilometers) else null
    summaryRow(parent, "Зміна пробігу", delta ?: "Немає повного покриття")
    if (delta != null && (current.mileage.estimated || prior.mileage.estimated)) {
        text(parent, "Порівняння пробігу містить оцінки.", 13, amber)
    }
    val moneyNow = current.expenses.associateBy { it.currency }
    val moneyThen = prior.expenses.associateBy { it.currency }
    if (moneyNow.isEmpty() && moneyThen.isEmpty()) summaryRow(parent, "Зміна загальних витрат", "Немає записів")
    for (currency in (moneyNow.keys + moneyThen.keys).sorted()) {
        val now = moneyNow[currency]?.totalMinor
        val then = moneyThen[currency]?.totalMinor
        summaryRow(parent, "Зміна загальних витрат · $currency", if (now != null && then != null)
            signed(now - then) { amount(it, currency) } else "Немає записів за один період")
    }
}

internal fun MainActivity.mileageSection(parent: LinearLayout, name: String) {
    space(parent, 22)
    divider(parent)
    space(parent, 18)
    text(parent, name, 19, snow, true).isAccessibilityHeading = true
    space(parent, 8)
}

internal fun MainActivity.summaryRow(parent: LinearLayout, name: String, value: String) {
    space(parent, 12)
    val line = row(parent)
    text(line, name, 15, mist, weight = 1f)
    text(line, value, 16, snow, true, weight = 1f).gravity = Gravity.END
}

private fun MainActivity.periodRow(parent: LinearLayout, name: String, period: MileagePeriod) {
    summaryRow(parent, name, period.meters?.let(::kilometers) ?: "Немає даних")
    if (period.meters == null) {
        text(parent, "Покриття відсутнє", 13, mist)
    } else {
        val percent = if (period.periodMillis > 0) {
            BigDecimal.valueOf(period.coveredMillis).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(period.periodMillis), 1, RoundingMode.HALF_UP)
        } else BigDecimal.ZERO
        val coverage = if (period.fullyCovered) "Повне покриття: 100%"
            else "Часткове покриття: ${decimal(percent, 1)}%"
        val source = period.sources.joinToString(" / ") { sourceLabel(it) }
        val interpolation = "Оцінка за часом".takeIf { period.interpolated }
        text(parent, listOfNotNull(coverage, source.takeIf { it.isNotBlank() }, interpolation)
            .joinToString(" · "), 13, if (!period.fullyCovered || period.estimated) amber else mist)
    }
}

private fun MainActivity.appendReadings(parent: LinearLayout, readings: List<OdometerReading>, zone: ZoneId, from: Int = 0) {
    val end = minOf(from + 30, readings.size)
    for (index in from until end) {
        val reading = readings[index]
        space(parent, 12)
        val line = row(parent)
        val content = column(line, 1f)
        text(content, kilometers(BigDecimal.valueOf(reading.meters)), 19, snow, true)
        text(content, formatReadingDate(reading, zone), 14, mist)
        text(content, sourceLabel(reading.source), 14, mist)
        if (reading.source == MileageSource.MANUAL) {
            val actions = column(parent)
            val buttons = row(actions)
            button(column(buttons, 1f), "Редагувати") { editReading(zone, reading) }
            buttons.addView(View(this), dp(6), 1)
            button(column(buttons, 1f), "Видалити") { confirmDelete(reading, zone) }.setTextColor(amber)
        }
        space(parent, 12)
        divider(parent)
    }
    if (end < readings.size) {
        val more = column(parent)
        button(more, "Показати ще") {
            parent.removeView(more)
            appendReadings(parent, readings, zone, end)
        }
    }
}

internal fun decimal(value: BigDecimal, places: Int = 3): String = NumberFormat.getNumberInstance(ukrainian).apply {
    maximumFractionDigits = places
    roundingMode = RoundingMode.HALF_UP
}.format(value)

internal fun kilometers(meters: BigDecimal): String = "${decimal(meters.movePointLeft(3))} км"

private fun formatReadingDate(reading: OdometerReading, zone: ZoneId): String =
    Instant.ofEpochMilli(reading.measuredAtUtc).atZone(zone).format(readingDate)

private fun sourceLabel(source: MileageSource): String = when (source) {
    MileageSource.MANUAL -> "Ручний показник"
    MileageSource.OBD -> "Одометр OBD"
    MileageSource.SPEED -> "Оцінка зі швидкості"
    MileageSource.GPS -> "GPS"
}

internal fun MainActivity.formContent() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(20), dp(4), dp(20), dp(8))
    isFocusableInTouchMode = true
}

@SuppressLint("SetTextI18n") // Ukrainian labels, ISO local dates and numeric values.
internal fun MainActivity.field(parent: LinearLayout, label: String, value: String,
                               type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS): EditText {
    text(parent, label, 13, mist)
    return EditText(this).apply {
        hint = label
        contentDescription = label
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        inputType = type
        setSingleLine(true)
        setText(value)
        parent.addView(this, -1, -2)
        space(parent, 8)
    }
}

internal fun MainActivity.trackMileageDialog(dialog: AlertDialog): AlertDialog {
    mileageDialog = dialog
    dialog.setOnDismissListener { if (mileageDialog == dialog) mileageDialog = null }
    return dialog
}

internal fun MainActivity.formScroll(form: LinearLayout) = ScrollView(this).apply {
    addView(form)
    isFillViewport = false
}

@SuppressLint("SetTextI18n") // The existing single-locale app uses Ukrainian copy.
private fun MainActivity.editReading(zone: ZoneId, reading: OdometerReading? = null) {
    val original = reading?.let { Instant.ofEpochMilli(it.measuredAtUtc).atZone(zone) }
    val initial = original ?: Instant.now().atZone(zone)
    val form = formContent()
    val date = field(form, "Дата (РРРР-ММ-ДД)", initial.toLocalDate().toString())
    val time = field(form, "Час (ГГ:ХХ[:СС])", initial.format(readingTime))
    val value = field(form, "Одометр, км", reading?.let { BigDecimal.valueOf(it.meters, 3).stripTrailingZeros().toPlainString() } ?: "",
        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
    value.keyListener = DigitsKeyListener.getInstance("0123456789,.")
    val offset = field(form, "Зсув UTC (за потреби)", "")
    text(form, "Лише при повторенні місцевого часу: наприклад, +02:00. Зона: $zone.", 13, mist)
    val message = text(form, "", 14, amber)
    val dialog = trackMileageDialog(AlertDialog.Builder(this)
        .setTitle(if (reading == null) "Додати показник" else "Редагувати показник")
        .setView(formScroll(form)).setNegativeButton("Скасувати", null)
        .setPositiveButton("Зберегти", null).show())
    form.requestFocus()

    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        message.text = ""
        val localDate = parseDate(date.text.toString())
        if (localDate == null) {
            date.error = "Введіть дійсну дату РРРР-ММ-ДД."
            return@setOnClickListener
        }
        val localTime = runCatching { LocalTime.parse(time.text.toString().trim(), DateTimeFormatter.ISO_LOCAL_TIME) }.getOrNull()
        if (localTime == null) {
            time.error = "Введіть час 00:00–23:59:59."
            return@setOnClickListener
        }
        val meters = runCatching {
            value.text.toString().trim().replace(',', '.').toBigDecimal().movePointRight(3).longValueExact()
        }.getOrNull()
        if (meters == null || meters < 0) {
            value.error = "Вкажіть невід’ємний пробіг із точністю до 0,001 км."
            return@setOnClickListener
        }
        val local = LocalDateTime.of(localDate, localTime)
        val validOffsets = zone.rules.getValidOffsets(local)
        val enteredOffset = offset.text.toString().trim()
        val selected = when {
            validOffsets.isEmpty() -> {
                time.error = "Цього місцевого часу не існує через зміну годинника."
                return@setOnClickListener
            }
            enteredOffset.isNotEmpty() -> {
                val explicit = runCatching { ZoneOffset.of(enteredOffset) }.getOrNull()
                if (explicit == null || explicit !in validOffsets) {
                    offset.error = "Допустимі зсуви: ${validOffsets.joinToString(" або ")}."
                    return@setOnClickListener
                }
                explicit
            }
            validOffsets.size == 1 -> validOffsets.single()
            original != null && original.toLocalDateTime().truncatedTo(ChronoUnit.SECONDS) == local && original.offset in validOffsets -> original.offset
            else -> {
                offset.error = "Цей час повторюється. Виберіть зсув: ${validOffsets.joinToString(" або ")}."
                return@setOnClickListener
            }
        }
        val unchangedTime = original != null && original.toLocalDateTime().truncatedTo(ChronoUnit.SECONDS) == local && original.offset == selected
        val timestamp = if (reading != null && unchangedTime) reading.measuredAtUtc else local.toInstant(selected).toEpochMilli()
        if (timestamp > System.currentTimeMillis()) {
            time.error = "Майбутній показник не є фактичним. Вкажіть минулий або поточний час."
            return@setOnClickListener
        }
        dialog.busy(true)
        scope.launch {
            try {
                app.mileage.save(timestamp, meters, reading?.id)
                dialog.dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                message.text = e.message ?: "Показник не відповідає сусіднім записам."
                dialog.busy(false)
            } catch (_: Exception) {
                message.text = "Не вдалося зберегти показник. Перевірте вільне місце й повторіть спробу."
                dialog.busy(false)
            }
        }
    }
}

private fun MainActivity.confirmDelete(reading: OdometerReading, zone: ZoneId) {
    val dialog = trackMileageDialog(AlertDialog.Builder(this)
        .setTitle("Видалити показник?")
        .setMessage("${kilometers(BigDecimal.valueOf(reading.meters))}\n${formatReadingDate(reading, zone)}\nПробіг буде перераховано.")
        .setNegativeButton("Скасувати", null).setPositiveButton("Видалити", null).show())
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        dialog.busy(true)
        scope.launch {
            try {
                app.mileage.delete(reading.id)
                dialog.dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                dialog.setMessage("Не вдалося видалити показник. Повторіть спробу.")
                dialog.busy(false)
            }
        }
    }
}

internal fun parseDate(value: String): LocalDate? = value.trim().takeIf { it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) }
    ?.let { runCatching { LocalDate.parse(it) }.getOrNull()?.takeIf { date -> date.year > 0 } }

private fun MainActivity.chooseMileageRange(range: Pair<LocalDate, LocalDate>, today: LocalDate, apply: (Pair<LocalDate, LocalDate>) -> Unit) {
    val form = formContent()
    val start = field(form, "Початок (РРРР-ММ-ДД)", range.first.toString())
    val end = field(form, "Кінець (РРРР-ММ-ДД)", range.second.toString())
    text(form, "Кінцева дата включена до періоду.", 13, mist)
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Довільний період")
        .setView(formScroll(form)).setNegativeButton("Скасувати", null).setPositiveButton("Застосувати", null).show())
    form.requestFocus()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val first = parseDate(start.text.toString())
        val last = parseDate(end.text.toString())
        when {
            first == null -> start.error = "Введіть дійсну початкову дату."
            last == null -> end.error = "Введіть дійсну кінцеву дату."
            last < first -> end.error = "Кінець має бути не раніше початку."
            last > today -> end.error = "Кінцева дата має бути не пізніше сьогодні."
            else -> {
                dialog.dismiss()
                apply(first to last)
            }
        }
    }
}

internal fun AlertDialog.busy(busy: Boolean) {
    getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !busy
    getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = !busy
    setCancelable(!busy)
    setCanceledOnTouchOutside(!busy)
}

@SuppressLint("SetTextI18n") // The existing single-locale app uses Ukrainian copy.
private fun MainActivity.chooseMileageZone(currentZone: String) {
    val form = formContent()
    val zones = reportingZoneIds.sorted()
    val phoneZone = ZoneId.systemDefault().id
    text(form, "Часова зона (IANA)", 13, mist)
    val input = AutoCompleteTextView(this).apply {
        hint = "Часова зона (IANA)"
        contentDescription = "Часова зона (IANA)"
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(true)
        setText(currentZone, false)
        threshold = 1
        setAdapter(ArrayAdapter(this@chooseMileageZone, android.R.layout.simple_dropdown_item_1line, zones))
        form.addView(this, -1, -2)
    }
    text(form, "Зона визначає межі місяців і відображення часу. Збережені моменти показників (UTC) не зміняться.", 13, mist)
    button(form, "Як на телефоні: $phoneZone") { input.setText(phoneZone, false) }
    val message = text(form, "", 14, amber)
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Часова зона звітів")
        .setView(formScroll(form)).setNegativeButton("Скасувати", null).setPositiveButton("Зберегти", null).show())
    form.requestFocus()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val selected = input.text.toString().trim()
        if (selected !in zones) {
            input.error = "Виберіть назву зі списку, наприклад Europe/Kyiv або UTC."
            return@setOnClickListener
        }
        dialog.busy(true)
        scope.launch {
            try {
                app.mileage.setZone(selected)
                dialog.dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                message.text = e.message ?: "Недійсна часова зона."
                dialog.busy(false)
            } catch (_: Exception) {
                message.text = "Не вдалося зберегти часову зону. Повторіть спробу."
                dialog.busy(false)
            }
        }
    }
}
