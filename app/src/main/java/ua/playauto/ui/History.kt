package ua.playauto

import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

private fun MainActivity.storageTask(task: suspend () -> Unit) {
    scope.launch {
        try {
            task()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            info("Історія недоступна", "Не вдалося виконати дію. Перевірте вільне місце й повторіть спробу.")
        }
    }
}

private fun <T> MainActivity.paginate(parent: LinearLayout, items: List<T>, draw: (T) -> Unit) {
    fun append(from: Int) {
        val end = minOf(from + 30, items.size)
        for (index in from until end) draw(items[index])
        if (end < items.size) {
            val more = column(parent)
            button(more, "Показати ще") {
                parent.removeView(more)
                append(end)
            }
        }
    }
    append(0)
}

internal fun MainActivity.history() {
    heading("Історія")
    val list = column(page)
    storageTask {
        // The open row leads to live status. Avoid rebuilding the list on each sample.
        app.repo.history().distinctUntilChangedBy { trips ->
            trips.map { it.id to it.endReason }
        }.collect { trips ->
            list.removeAllViews()
            if (trips.isEmpty()) {
                space(list, 36)
                text(list, "Поїздок поки немає", 21, snow, true)
                space(list, 8)
                text(list, if (BuildConfig.DEMO) "Відтворіть поїздку на екрані «Стан»."
                    else "Поїздка з’явиться після першого показника від автомобіля.", color = mist)
                button(list, "До екрана стану") { show(Tab.STATUS) }
            }
            paginate(list, trips) { trip ->
                val line = row(list).apply {
                    background = ripple(ink)
                    setPadding(0, dp(18), dp(4), dp(18))
                    setOnClickListener {
                        if (trip.endReason == null) show(Tab.STATUS) else show(Tab.HISTORY, trip)
                    }
                }
                val content = column(line, 1f)
                text(content, localTime(trip.startedAtUtc, "d MMMM yyyy · HH:mm:ss"), 18, snow, true)
                space(content, 6)
                val time = if (trip.endReason == null) "Запис триває" else duration(trip.durationMs)
                text(content, "$time  ·  ${label(trip.startSource)}", 14, mist)
                if (trip.endReason == "interrupted") text(content, label("interrupted"), 14, amber)
                text(line, "›", 26, mint)
                divider(list)
            }
        }
    }
}

internal fun MainActivity.details(trip: Summary) {
    text(page, "‹  До історії", 15, mint, true).apply {
        minimumHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
        setOnClickListener { show(Tab.HISTORY) }
    }
    heading(localTime(trip.startedAtUtc, "d MMMM yyyy"))
    text(page, localTime(trip.startedAtUtc, "HH:mm:ss") + "  ·  " + label(trip.startSource) + "  ·  №${trip.id}", color = mist)
    space(page, 20)
    text(page, duration(trip.durationMs), 36, mint, true)
    text(page, "Від першого до останнього виміру", 14, mist)
    val endedAt = localTime(trip.startedAtUtc + trip.durationMs, "d MMMM yyyy · HH:mm:ss")
    text(page, "Завершення · $endedAt", 15, mist)
    space(page, 12)
    text(page, "Вимірів  ${trip.count}    ·    Розривів  ${trip.gaps}", 15, snow, true)
    space(page, 6)
    trip.endReason?.let { text(page, label(it), 15, mist) }

    section("Показники поїздки")
    val metrics = column(page)
    storageTask {
        app.repo.metrics(trip.id)?.let { tripMetricRows(metrics, it) }
            ?: text(metrics, "Поїздка недоступна.", 15, mist)
    }

    section("Максимальні значення")
    fun maximum(name: String, pid: Pid, value: Double?) {
        space(page, 10)
        val line = row(page)
        text(line, name, 15, mist, weight = 1f)
        text(line, value?.let { "${number(it)} ${pid.unit}" } ?: "Немає даних", 15, snow, true, 1f)
            .gravity = Gravity.END
    }
    maximum("Оберти", Pid.RPM, trip.rpm)
    maximum("Температура рідини", Pid.TEMP, trip.temp)
    button(page, "Покриття даними") { coverage(trip) }

    section("Події")
    text(page, "Час від першого виміру", 14, mist)
    val events = column(page)
    storageTask {
        val rows = app.repo.events(trip.id)
        paginate(events, rows) { event ->
            space(events, 14)
            val title = when (event.kind) {
                "gap" -> "Розрив"
                "resume" -> "Відновлення"
                "end" -> "Завершення"
                else -> "Помилка"
            }
            val time = duration(event.offsetMs) + String.format(ukrainian, ",%03d", event.offsetMs % 1000)
            text(events, "$time   ·   $title", 15, if (event.kind == "gap" || event.kind == "error") amber else mint, true)
            space(events, 4)
            text(events, label(event.reason), 14, mist)
        }
    }
    space(page, 24)
    button(page, "Видалити поїздку") {
        trackMileageDialog(AlertDialog.Builder(this).setTitle("Видалити поїздку №${trip.id}?")
            .setMessage("Її виміри та події буде видалено назавжди.")
            .setNegativeButton("Скасувати", null)
            .setPositiveButton("Видалити") { _, _ ->
                storageTask {
                    app.repo.delete(trip.id)
                    show(Tab.HISTORY)
                }
            }.show())
    }.setTextColor(amber)
}

private fun MainActivity.coverage(trip: Summary) {
    val input = EditText(this).apply {
        hint = "Секунди до паркування"
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }
    val container = LinearLayout(this).apply {
        setPadding(dp(20), 0, dp(20), 0)
        addView(input, -1, -2)
    }
    val dialog = trackMileageDialog(AlertDialog.Builder(this).setTitle("Покриття даними")
        .setMessage("Введіть час від першого виміру до фактичного паркування в секундах. Порожні інтервали після останнього виміру також враховуються.")
        .setView(container).setNegativeButton("Скасувати", null).setPositiveButton("Обчислити", null).show())
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val ms = runCatching {
            input.text.toString().replace(',', '.').toBigDecimal().movePointRight(3).longValueExact()
        }.getOrNull()
        if (ms == null || ms <= 0) {
            input.error = "Введіть додатне число з точністю до мілісекунди."
        } else {
            dialog.dismiss()
            storageTask {
                val (occupied, total) = app.repo.coverage(trip.id, ms)
                val percent = number(occupied * 100.0 / total)
                info("Покриття $percent %", "Інтервалів по 10 с з вимірами — $occupied із $total. Неповний кінцевий інтервал також враховано.")
            }
        }
    }
}
