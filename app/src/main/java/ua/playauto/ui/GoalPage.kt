package ua.playauto

import android.app.AlertDialog
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.DigitsKeyListener
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

internal fun MainActivity.goalRows(parent: LinearLayout, snapshot: AnalyticsSnapshot, goals: List<MonthlyGoal>,
                                   today: LocalDate) {
    val bucket = snapshot.months.last()
    val month = bucket.month
    val goal = goals.firstOrNull { it.monthEpochDay == month.atDay(1).toEpochDay() }
    mileageSection(parent, "Цілі та бюджети")
    text(parent, "${bucket.slice.range.first} — ${bucket.slice.range.last} (включно)", 13, mist)
    if (bucket.partial) text(parent, "Показано прогрес за вибрані дні до повного місячного ліміту.", 13, amber)
    button(parent, "Редагувати цілі місяця") { editGoal(month, today, goals) }
    val currency = goal?.currency
    val spent = bucket.slice.expenses.firstOrNull { it.currency == currency }
    val mileageBasis = snapshot.goalMileageBaseline
    progressRows(parent, "Ліміт пробігу", goal?.mileageLimitMeters, bucket.slice.mileage.meters,
        mileageBasis.averageMonthlyMeters, ::kilometers,
        complete = bucket.slice.mileage.fullyCovered)
    if (mileageBasis.averageMonthCount > 0) {
        text(parent, "База пробігу · повних місяців з покриттям: ${mileageBasis.averageMonthCount}" +
            if (mileageBasis.averageEstimated) " · Містить оцінки" else "", 13, mist)
    }
    if (goal != null) {
        val historical = snapshot.goalExpenseBaseline.firstOrNull { it.currency == currency }
        val format: (BigDecimal) -> String = { amount(it, goal.currency) }
        progressRows(parent, "Бюджет пального", goal.fuelBudgetMinor, spent?.fuelMinor, historical?.fuelMinor, format)
        progressRows(parent, "Бюджет обслуговування", goal.maintenanceBudgetMinor, spent?.maintenanceMinor,
            historical?.maintenanceMinor, format)
        progressRows(parent, "Загальний бюджет", goal.totalBudgetMinor, spent?.totalMinor, historical?.totalMinor, format)
        historical?.let {
            text(parent, "База витрат · ${it.firstMonth} — ${it.lastMonth} · місяців: ${it.months}", 13, mist)
        }
    } else {
        text(parent, "Бюджети на цей місяць ще не встановлені.", 13, mist)
    }
    val savings = projectedFuelSavings(mileageBasis.averageMonthlyMeters, goal)
    summaryRow(parent, "Прогноз економії пального", savings?.let { money(it, requireNotNull(goal).currency) }
        ?: "Недоступний")
    text(parent, if (savings != null) "Скорочення місячного пробігу × задана витрата ÷ 100 × ціна літра."
        else "Потрібні середній пробіг, ліміт, орієнтовна витрата й ціна літра.", 13, mist)
    if (month == YearMonth.from(today)) forecastRows(parent, snapshot.spendingForecast, goal)
}

private fun MainActivity.progressRows(parent: LinearLayout, label: String, target: Long?, actual: BigDecimal?,
                                      baseline: BigDecimal?, format: (BigDecimal) -> String, complete: Boolean = true) {
    val limit = target?.let(BigDecimal::valueOf)
    summaryRow(parent, label, limit?.let(format) ?: "Не встановлено")
    if (actual != null) {
        val used = format(actual)
        val detail = if (complete) "Відомий результат · $used" else "Часткове покриття · $used"
        text(parent, detail, 13, if (complete) mist else amber)
        if (limit != null) {
            val difference = actual - limit
            val status = when {
                difference.signum() > 0 -> "Перевищення на ${format(difference)}"
                !complete -> "Решта ліміту невідома"
                difference.signum() == 0 -> "Ліміт вичерпано"
                else -> "Залишок ${format(difference.negate())}"
            }
            text(parent, status, 13, if (difference.signum() > 0) amber else mist)
            if (limit.signum() > 0) chartProgressBar(parent, actual, limit, difference.signum() > 0)
        }
    } else if (target != null) text(parent, "Немає даних про прогрес.", 13, mist)
    baseline?.let { text(parent, "Історичне середнє · ${format(it)}", 13, mist) }
}

private fun MainActivity.chartProgressBar(parent: LinearLayout, actual: BigDecimal, limit: BigDecimal, exceeded: Boolean) {
    val progress = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1_000
        progress = actual.min(limit).movePointRight(3).divide(limit, MathContext.DECIMAL128).toInt()
        progressTintList = android.content.res.ColorStateList.valueOf(if (exceeded) amber else mint)
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    parent.addView(progress, -1, dp(12))
}

private fun MainActivity.forecastRows(parent: LinearLayout, forecast: SpendingForecast, goal: MonthlyGoal?) {
    if (forecast.totalsMinor.isEmpty()) {
        summaryRow(parent, "Прогноз місячних витрат", "Недоступний")
        text(parent, if (forecast.completedDays < 7) "Потрібно щонайменше 7 завершених днів."
            else "За завершені дні немає записів витрат.", 13, mist)
        return
    }
    val observed = requireNotNull(forecast.observed)
    for ((currency, estimate) in forecast.totalsMinor) {
        summaryRow(parent, "Прогноз місячних витрат · $currency", amount(estimate, currency))
        if (goal?.currency == currency) goal.totalBudgetMinor?.let { limit ->
            val difference = estimate - BigDecimal.valueOf(limit)
            if (difference.signum() > 0) text(parent, "Прогнозоване перевищення · ${amount(difference, currency)}", 13, amber)
        }
    }
    text(parent, "${observed.first} — ${observed.last} · Записані витрати ÷ ${forecast.completedDays} завершених днів × ${forecast.monthLength} днів місяця.",
        13, mist)
}

private fun MainActivity.editGoal(month: YearMonth, today: LocalDate, goals: List<MonthlyGoal>) {
    val form = formContent()
    val monthInput = field(form, "Місяць (РРРР-ММ)", month.toString())
    val currency = field(form, "Валюта (ISO)", "")
    val limit = goalNumber(form, "Ліміт пробігу, км")
    val fuel = goalNumber(form, "Бюджет пального")
    val service = goalNumber(form, "Бюджет обслуговування")
    val total = goalNumber(form, "Загальний бюджет")
    text(form, "Для прогнозу економії", 15, snow, true)
    val consumption = goalNumber(form, "Витрата, л/100 км")
    val price = goalNumber(form, "Ціна літра")
    text(form, "Порожнє поле пропускається. Бюджети й ціна літра вказуються в одній валюті на місяць.", 13, mist)
    val message = text(form, "", 14, amber)
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Цілі місяця")
        .setView(formScroll(form)).setNegativeButton("Скасувати", null)
        .setNeutralButton("Видалити цілі", null).setPositiveButton("Зберегти", null).show())
    form.requestFocus()
    val remove = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
    val byMonth = goals.associateBy { YearMonth.from(LocalDate.ofEpochDay(it.monthEpochDay)) }
    var loadedMonth = month
    fun load(chosen: YearMonth) {
        loadedMonth = chosen
        val goal = byMonth[chosen]
        val code = goal?.currency ?: "UAH"
        val scale = Fuel.currencyScale(code)
        currency.setText(code)
        limit.setText(goalValue(goal?.mileageLimitMeters, 3))
        fuel.setText(goalValue(goal?.fuelBudgetMinor, scale))
        service.setText(goalValue(goal?.maintenanceBudgetMinor, scale))
        total.setText(goalValue(goal?.totalBudgetMinor, scale))
        consumption.setText(goalValue(goal?.consumptionMillilitersPer100Km, 3))
        price.setText(goalValue(goal?.priceMillisPerLiter, 3))
        remove.isEnabled = goal != null
    }
    load(month)
    monthInput.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            parseGoalMonth(s.toString())?.takeIf { it != loadedMonth }?.let(::load)
        }
        override fun afterTextChanged(s: Editable?) = Unit
    })

    fun persist(chosen: YearMonth, work: suspend () -> Unit) {
        dialog.busy(true)
        monthInput.isEnabled = false
        remove.isEnabled = false
        scope.launch {
            try {
                work()
                dialog.dismiss()
                if (chosen != month) {
                    if (chosen.atDay(1) <= today) {
                        mileageRange = chosen.atDay(1) to minOf(chosen.atEndOfMonth(), today)
                        statisticsFilter = StatisticsFilter.CUSTOM
                        show(Tab.MILEAGE)
                    } else {
                        Toast.makeText(this@editGoal, "Цілі на $chosen оновлено.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                message.text = e.message
                dialog.busy(false)
                monthInput.isEnabled = true
                remove.isEnabled = byMonth[loadedMonth] != null
            } catch (_: Exception) {
                message.text = "Не вдалося зберегти зміни. Повторіть спробу."
                dialog.busy(false)
                monthInput.isEnabled = true
                remove.isEnabled = byMonth[loadedMonth] != null
            }
        }
    }

    remove.setOnClickListener {
        val chosen = parseGoalMonth(monthInput.text.toString()) ?: return@setOnClickListener
        val original = byMonth[chosen] ?: return@setOnClickListener
        persist(chosen) { app.goals.delete(chosen, expected = original) }
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        message.text = ""
        val chosen = parseGoalMonth(monthInput.text.toString())
        if (chosen == null) {
            monthInput.error = "Введіть дійсний місяць."
            return@setOnClickListener
        }
        val code = currency.text.toString().trim().uppercase(Locale.ROOT)
        val scale = runCatching { Fuel.currencyScale(code) }.getOrElse {
            currency.error = it.message
            return@setOnClickListener
        }
        fun EditText.fixed(scale: Int): Long? = if (text.isBlank()) null else try {
            Fuel.parseFixed(text.toString(), scale)
        } catch (_: IllegalArgumentException) {
            error = "Вкажіть невід’ємне число."
            throw InvalidGoalNumber()
        } catch (_: ArithmeticException) {
            error = "Число завелике або має забагато знаків після коми."
            throw InvalidGoalNumber()
        }
        val draft = try {
            MonthlyGoal(monthEpochDay = chosen.atDay(1).toEpochDay(), currency = code,
                mileageLimitMeters = limit.fixed(3), fuelBudgetMinor = fuel.fixed(scale),
                maintenanceBudgetMinor = service.fixed(scale), totalBudgetMinor = total.fixed(scale),
                consumptionMillilitersPer100Km = consumption.fixed(3), priceMillisPerLiter = price.fixed(3))
        } catch (_: InvalidGoalNumber) {
            return@setOnClickListener
        }
        persist(chosen) { app.goals.save(draft, expected = byMonth[chosen]) }
    }
}

private class InvalidGoalNumber : RuntimeException()

private fun MainActivity.goalNumber(form: LinearLayout, label: String) =
    field(form, label, "", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL).apply {
        keyListener = DigitsKeyListener.getInstance("0123456789,.")
    }

private fun goalValue(value: Long?, scale: Int) =
    value?.let { BigDecimal.valueOf(it, scale).stripTrailingZeros().toPlainString() }.orEmpty()

private fun parseGoalMonth(value: String): YearMonth? = value.trim().takeIf { it.matches(Regex("[0-9]{4}-[0-9]{2}")) }
    ?.let { runCatching { YearMonth.parse(it) }.getOrNull()?.takeIf { month -> month.year > 0 } }
