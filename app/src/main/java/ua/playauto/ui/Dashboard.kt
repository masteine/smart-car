package ua.playauto

import android.view.Gravity
import android.view.View
import android.widget.TextView
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun localTime(utc: Long, pattern: String): String =
    DateTimeFormatter.ofPattern(pattern, ukrainian).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(utc))

internal fun MainActivity.dashboard() {
    val status = text(page, "", 16, mint, true).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    space(page, 10)
    val dial = SpeedDial(this)
    page.addView(dial, -1, dp(204))
    val engine = row(page)
    fun gauge(pid: Pid): TextView {
        val group = column(engine, 1f)
        text(group, if (pid == Pid.TEMP) "Охол. рідина" else pid.title, 14, mist).gravity = Gravity.CENTER
        space(group, 5)
        return text(group, "", 20, snow, true).apply { gravity = Gravity.CENTER }
    }
    val rpm = gauge(Pid.RPM)
    engine.addView(View(this).apply { setBackgroundColor(rule) }, dp(1), dp(36))
    val temp = gauge(Pid.TEMP)
    space(page, 18)
    divider(page)
    fun connection(title: String): TextView {
        space(page, 12)
        val line = row(page)
        text(line, title, 14, mist, weight = 0.43f)
        return text(line, "", 14, snow, true, 0.57f).apply { gravity = Gravity.END }
    }
    val projection = connection("Android Auto")
    val adapter = connection("ELM327")
    val last = connection("Останній вимір")
    space(page, 16)
    val note = text(page, "", 14, mist).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val action = button(page, "", true) {
        when {
            app.live.value.phase != Phase.IDLE -> app.start("stop")
            BuildConfig.DEMO -> app.start("demo")
            app.settings.elm.isEmpty() || !bluetoothAllowed() -> show(Tab.SETTINGS)
            else -> app.start("manual")
        }
    }
    val demoHistory = if (BuildConfig.DEMO) button(page, "Переглянути історію") { show(Tab.HISTORY) } else null

    val extra = column(page)
    space(extra, 20)
    divider(extra)
    space(extra, 14)
    text(extra, "Показники двигуна", 19, snow, true).isAccessibilityHeading = true
    val extraRows = listOf(Pid.LOAD, Pid.MAP_PRESSURE, Pid.TIMING, Pid.INTAKE_TEMP,
        Pid.MAF, Pid.THROTTLE, Pid.RUN_TIME).associateWith { pid ->
        val line = row(extra).apply { setPadding(0, dp(6), 0, dp(6)) }
        text(line, pid.title, 14, mist, weight = 1f)
        val reading = text(line, "", 15, snow, true).apply { gravity = Gravity.END }
        line to reading
    }
    val percent = NumberFormat.getInstance(ukrainian).apply { maximumFractionDigits = 1 }

    update = { state ->
        val idle = state.phase == Phase.IDLE
        val setup = app.settings.elm.isEmpty() || !bluetoothAllowed()
        status.text = when (state.phase) {
            Phase.IDLE -> if (state.lastUtc != null) "Останні показники" else if (app.settings.auto) "Очікуємо поїздку" else "Запис вимкнено"
            Phase.WAITING -> "Очікуємо Android Auto"
            Phase.TESTING -> "Перевіряємо адаптер"
            Phase.CONNECTING -> "Підключаємо ELM327"
            Phase.RECORDING -> "●  Запис триває · " + label(state.source)
            Phase.GRACE -> "Розрив зв’язку"
        }
        status.setTextColor(when (state.phase) {
            Phase.GRACE -> amber
            Phase.IDLE -> mist
            else -> mint
        })
        fun missing(pid: Pid) = when {
            pid in state.errors -> "Помилка"
            state.supported?.contains(pid) == false -> "Недоступно"
            state.phase == Phase.GRACE -> "Немає зв’язку"
            else -> null
        }
        fun paint(view: TextView, pid: Pid) {
            val noteText = missing(pid)
            val value = state.values[pid]?.let(::number) ?: "—"
            view.text = noteText ?: "$value ${pid.unit}"
            view.textSize = if (noteText != null) 15f else 19f
            view.setTextColor(if (pid in state.errors) amber else snow)
        }
        paint(rpm, Pid.RPM)
        paint(temp, Pid.TEMP)
        val missingSpeed = missing(Pid.SPEED)
        dial.display(state.values[Pid.SPEED].takeIf { missingSpeed == null }, missingSpeed ?: "км/год",
            Pid.SPEED in state.errors)
        var hasExtras = false
        for ((pid, views) in extraRows) {
            val (line, reading) = views
            val value = state.values[pid]
            if (value == null || state.phase == Phase.GRACE || state.supported?.contains(pid) != true ||
                pid in state.errors) {
                line.visibility = View.GONE
                continue
            }
            hasExtras = true
            line.visibility = View.VISIBLE
            reading.text = when (pid) {
                Pid.RUN_TIME -> duration(value.toLong() * 1_000)
                Pid.THROTTLE, Pid.LOAD -> "${percent.format(value)} ${pid.unit}"
                else -> "${number(value)} ${pid.unit}"
            }
        }
        extra.visibility = if (hasExtras) View.VISIBLE else View.GONE
        projection.text = when (state.projection) {
            Projection.UNKNOWN -> "Невідомо"
            Projection.OFF -> "Без проєкції"
            Projection.ON -> "Проєкція активна"
        }
        projection.setTextColor(if (state.projection == Projection.ON) mint else snow)
        adapter.text = state.elm
        last.text = state.lastUtc?.let { localTime(it, "HH:mm:ss") } ?: "Немає даних"
        note.text = state.message.ifEmpty {
            when {
                BuildConfig.DEMO -> "Симуляція поїздки з розривом і відновленням зв’язку. Авто не потрібне."
                idle && setup -> "На стоянці виберіть адаптер, щоб отримувати показники двигуна."
                idle && app.settings.auto -> "Запис почнеться після підключення Android Auto та першого виміру з ELM327."
                idle -> "Починайте запис на стоянці."
                else -> ""
            }
        }
        action.text = when {
            !idle -> "Зупинити"
            BuildConfig.DEMO -> "Відтворити поїздку"
            setup -> "Налаштувати ELM327"
            else -> "Почати вручну"
        }
        demoHistory?.visibility = if (idle && state.lastUtc != null) View.VISIBLE else View.GONE
    }
}
