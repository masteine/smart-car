package ua.playauto

import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import java.math.BigDecimal
import java.math.MathContext

private const val MONTHS_PER_CHART_PAGE = 12
private const val NO_CHART_DATA = "Немає даних"

private data class ChartSeries(
    val currency: String?,
    val value: (AnalyticsMonth) -> BigDecimal?,
    val format: (BigDecimal) -> String,
    val maximum: BigDecimal
)

private data class MonthChart(
    val title: String,
    val series: List<ChartSeries>,
    val mileageDetail: Boolean = false
)

/** The monthly bars share the clipped calendar bounds of their summary cards. */
internal fun MainActivity.analyticsCharts(parent: LinearLayout, months: List<AnalyticsMonth>, expenses: List<ExpenseCurrency>) {
    if (months.isEmpty()) return
    fun series(currency: String?, value: (AnalyticsMonth) -> BigDecimal?, format: (BigDecimal) -> String) =
        ChartSeries(currency, value, format, months.maxOf { value(it) ?: BigDecimal.ZERO })

    val fuelCurrencies = expenses.filter { it.fuelMinor != null }.map { it.currency }
    val allCurrencies = expenses.map { it.currency }
    val charts = listOf(
        MonthChart("Пробіг за місяцями", listOf(series(null, { it.slice.mileage.meters }, ::kilometers)), mileageDetail = true),
        MonthChart("Витрати на пальне за місяцями", fuelCurrencies.map { currency ->
            series(currency, { it.fuelTotal(currency)?.paidMinor }, { amount(it, currency) })
        }),
        MonthChart("Придбане пальне за місяцями", listOf(series(null, { it.slice.fuel.totalMilliliters }, ::liters))),
        MonthChart("Динаміка фактичної ціни літра", fuelCurrencies.map { currency ->
            series(currency, { it.fuelTotal(currency)?.effectivePrice }, { price(it, currency) })
        }),
        MonthChart("Загальні витрати за місяцями", allCurrencies.map { currency ->
            series(currency, { it.expenseTotal(currency)?.totalMinor }, { amount(it, currency) })
        }),
        MonthChart("Динаміка вартості кілометра", allCurrencies.map { currency ->
            series(currency, { it.expenseTotal(currency)?.perKilometer }, { perKilometer(it, currency) })
        })
    )

    val plot = column(parent)
    fun render(end: Int) {
        val start = maxOf(0, end - MONTHS_PER_CHART_PAGE)
        plot.removeAllViews()
        if (months.size > MONTHS_PER_CHART_PAGE) {
            mileageSection(plot, "Графіки за місяцями")
            text(plot, "Місяці ${start + 1}–$end з ${months.size}", 14, mist)
            val actions = row(plot)
            if (start > 0) button(column(actions, 1f), "Попередні місяці") { render(start) }
            if (end < months.size) {
                if (start > 0) actions.addView(View(this), dp(6), 1)
                button(column(actions, 1f), "Наступні місяці") { render(minOf(end + MONTHS_PER_CHART_PAGE, months.size)) }
            }
        }
        for (chart in charts) {
            mileageSection(plot, chart.title)
            if (chart.series.isEmpty()) text(plot, NO_CHART_DATA, 14, mist)
            for (trace in chart.series) {
                trace.currency?.let { text(plot, it, 16, snow, true).isAccessibilityHeading = true }
                for (month in months.subList(start, end)) {
                    val value = trace.value(month)
                    val detail = monthDetail(month, chart.mileageDetail)
                    chartBar(plot, month.month.toString(), value, trace.maximum, value?.let(trace.format), detail)
                }
                space(plot, 8)
            }
        }
    }
    render(months.size)
    categoryChart(parent, expenses)
}

private fun AnalyticsMonth.fuelTotal(currency: String) = slice.fuel.currencies.firstOrNull { it.currency == currency }

private fun AnalyticsMonth.expenseTotal(currency: String) = slice.expenses.firstOrNull { it.currency == currency }

internal fun perKilometer(value: BigDecimal, currency: String) =
    money(value, currency, maxOf(2, Fuel.currencyScale(currency))) + "/км"

private fun monthDetail(month: AnalyticsMonth, showMileage: Boolean = false): String? = buildList {
    if (month.partial) add("Неповний місяць · ${month.slice.range.first} — ${month.slice.range.last}")
    if (showMileage && month.slice.mileage.meters != null) {
        if (!month.slice.mileage.fullyCovered) add("Часткове покриття")
        if (month.slice.mileage.interpolated) add("Оцінка за часом")
        if (MileageSource.SPEED in month.slice.mileage.sources) add("Оцінка зі швидкості")
    }
}.joinToString(" · ").ifEmpty { null }

private fun ExpenseCurrency.categoryAmounts(): List<Pair<String, BigDecimal>> = buildList {
    fuelMinor?.let { add("Пальне" to it) }
    categoriesMinor.forEach { (category, amount) -> add(category.label to amount) }
}

private fun MainActivity.categoryChart(parent: LinearLayout, expenses: List<ExpenseCurrency>) {
    mileageSection(parent, "Розподіл витрат за категоріями")
    if (expenses.isEmpty()) text(parent, NO_CHART_DATA, 14, mist)
    for (expense in expenses) {
        text(parent, expense.currency, 16, snow, true).isAccessibilityHeading = true
        val categories = expense.categoryAmounts()
        val maximum = categories.maxOfOrNull { it.second } ?: BigDecimal.ZERO
        for ((name, value) in categories) {
            chartBar(parent, name, value, maximum, amount(value, expense.currency))
        }
        space(parent, 8)
    }
}

private fun MainActivity.chartBar(parent: LinearLayout, label: String, value: BigDecimal?, maximum: BigDecimal,
                                  formatted: String?, detail: String? = null) {
    space(parent, 10)
    val line = row(parent)
    text(line, label, 14, mist, weight = 1f)
    text(line, formatted ?: NO_CHART_DATA, 15, snow, true, weight = 1f).gravity = Gravity.END
    if (value != null) {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply { setColor(panel); cornerRadius = dp(4).toFloat() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        // Floating point sets visual widths. All displayed amounts retain decimal precision.
        val fraction = if (maximum.signum() > 0) value.divide(maximum, MathContext.DECIMAL64).toFloat().coerceIn(0f, 1f) else 0f
        if (fraction > 0f) bar.addView(View(this).apply {
            background = GradientDrawable().apply { setColor(mint); cornerRadius = dp(4).toFloat() }
        }, LinearLayout.LayoutParams(0, -1, fraction))
        if (fraction < 1f) bar.addView(View(this), LinearLayout.LayoutParams(0, -1, 1f - fraction))
        parent.addView(bar, -1, dp(7))
    }
    detail?.let { text(parent, it, 12, amber) }
}

internal fun MainActivity.showAnnualReport(report: AnnualReport, previous: () -> Unit, next: (() -> Unit)?,
                                           selectYear: ((Int) -> Unit)? = null, latestYear: Int = report.year) {
    val content = formContent()
    lateinit var dialog: AlertDialog
    text(content, "Звіт за ${report.year} рік", 17, snow, true).isAccessibilityHeading = true
    text(content, "${report.range.first} — ${report.range.last} (включно)", 14, mist)
    if (report.year > 1 || next != null) {
        val navigation = row(content)
        if (report.year > 1) button(column(navigation, 1f), "Попередній рік") {
            dialog.dismiss()
            previous()
        }
        if (next != null) {
            if (report.year > 1) navigation.addView(View(this), dp(6), 1)
            button(column(navigation, 1f), "Наступний рік") {
                dialog.dismiss()
                next()
            }
        }
    }

    mileageSection(content, "Підсумки за рік")
    if (report.totals.isEmpty()) text(content, "Немає записів про витрати", 14, mist)
    for (expense in report.totals) {
        val currency = expense.currency
        summaryRow(content, "Загальні витрати · $currency", amount(expense.totalMinor, currency))
        summaryRow(content, "Обслуговування · $currency", annualAmount(expense.maintenanceMinor, currency))
        for ((name, value) in expense.categoryAmounts()) {
            summaryRow(content, name, amount(value, currency))
        }
        space(content, 8)
    }

    mileageSection(content, "Витрати за місяцями")
    for (month in report.months) {
        space(content, 12)
        text(content, month.month.toString(), 16, snow, true).isAccessibilityHeading = true
        monthDetail(month)?.let { text(content, it, 13, amber) }
        if (month.slice.expenses.isEmpty()) text(content, "Немає записів про витрати", 14, mist)
        for (expense in month.slice.expenses) {
            val currency = expense.currency
            summaryRow(content, "Усього · $currency", amount(expense.totalMinor, currency))
            summaryRow(content, "Пальне · $currency", annualAmount(expense.fuelMinor, currency))
            summaryRow(content, "Обслуговування · $currency", annualAmount(expense.maintenanceMinor, currency))
            for ((category, value) in expense.categoriesMinor) {
                summaryRow(content, "${category.label} · $currency", amount(value, currency))
            }
        }
    }

    val builder = AlertDialog.Builder(this).setTitle("Річний фінансовий звіт").setView(formScroll(content))
        .setPositiveButton("Закрити", null)
    if (selectYear != null) builder.setNeutralButton("Вибрати рік", null)
    dialog = trackMileageDialog(builder.show())
    if (selectYear != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        dialog.dismiss()
        chooseAnnualYear(report.year, latestYear, selectYear)
    }
}

private fun annualAmount(value: BigDecimal?, currency: String) = value?.let { amount(it, currency) } ?: "Немає записів"

private fun MainActivity.chooseAnnualYear(year: Int, latestYear: Int, select: (Int) -> Unit) {
    val form = formContent()
    val input = field(form, "Рік (РРРР)", year.toString(), InputType.TYPE_CLASS_NUMBER)
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Рік фінансового звіту")
        .setView(formScroll(form)).setNegativeButton("Скасувати", null).setPositiveButton("Показати", null).show())
    form.requestFocus()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val selected = input.text.toString().trim().toIntOrNull()
        if (selected == null || selected !in 1..latestYear) {
            input.error = "Вкажіть рік від 1 до $latestYear."
            return@setOnClickListener
        }
        dialog.dismiss()
        select(selected)
    }
}
