package ua.playauto

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

internal val ink = 0xff0b141b.toInt()
internal val panel = 0xff192932.toInt()
internal val rule = 0xff2b404b.toInt()
internal val snow = 0xffeef6f8.toInt()
internal val mist = 0xffa6bbc5.toInt()
internal val mint = 0xff70e9bb.toInt()
internal val amber = 0xffffc983.toInt()
internal val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
internal val ukrainian: Locale = Locale.forLanguageTag("uk-UA")

internal fun number(value: Double) = NumberFormat.getInstance(ukrainian).format(value)

internal fun duration(ms: Long) = String.format(ukrainian, "%02d:%02d:%02d",
    ms / 3600000, ms / 60000 % 60, ms / 1000 % 60)

// Scale marks are decorative. Accessibility reads the exact speed or its availability.
internal class SpeedDial(context: Context) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = medium
        strokeCap = Paint.Cap.ROUND
    }
    private var valueText = "—"
    private var caption = ""
    private var sweep = 0f
    private var accent = mint
    private var animation: ValueAnimator? = null

    fun display(speed: Double?, note: String, warning: Boolean) {
        val next = speed?.let(::number) ?: "—"
        if (next == valueText && note == caption) return
        valueText = next
        caption = note
        accent = if (warning) amber else mint
        contentDescription = if (speed == null) "Швидкість. $note" else "Швидкість $next км/год"
        animation?.cancel()
        val target = (speed ?: 0.0).toFloat().coerceIn(0f, 260f)
        animation = ValueAnimator.ofFloat(sweep, target).apply {
            duration = 250
            addUpdateListener { sweep = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animation?.end()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val scale = minOf(width / 316f, height / 214f)
        canvas.save()
        canvas.translate(width / 2f, height / 2f + scale * 42f)
        canvas.scale(scale, scale)
        brush.style = Paint.Style.STROKE
        brush.strokeWidth = 4f
        brush.color = rule
        canvas.drawArc(-142f, -142f, 142f, 142f, 156f, 228f, false, brush)
        brush.color = accent
        if (sweep > 0) canvas.drawArc(-142f, -142f, 142f, 142f, 156f, 228f * sweep / 260f, false, brush)
        brush.style = Paint.Style.FILL
        for (speed in 0..260 step 5) {
            val theta = Math.toRadians(156.0 + speed * 228.0 / 260)
            val x = cos(theta).toFloat()
            val y = sin(theta).toFloat()
            val major = speed % 20 == 0
            val radius = if (major) 117f else 124f
            brush.strokeWidth = if (major) 2.4f else 1.5f
            brush.color = when {
                speed <= sweep -> accent
                major -> mist
                else -> 0xff4e6976.toInt()
            }
            canvas.drawLine(x * radius, y * radius, x * 131, y * 131, brush)
            if (speed % 40 == 0) {
                brush.textSize = 12f
                canvas.drawText(speed.toString(), x * 99, y * 99 + 4, brush)
            }
        }
        brush.color = snow
        brush.textSize = 74f
        canvas.drawText(valueText, 0f, 3f, brush)
        brush.color = if (valueText == "—" && accent == mint) mist else accent
        brush.textSize = 15f
        canvas.drawText(caption, 0f, 37f, brush)
        canvas.restore()
    }
}

internal enum class Tab(val title: String) {
    STATUS("Стан"), HISTORY("Історія"), SETTINGS("Налаштування"), MILEAGE("Статистика")
}

@android.annotation.SuppressLint("ViewConstructor") // Constructed programmatically with a required destination.
internal class TabIcon(context: Context, private val tab: Tab, color: Int) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.scale(width / 24f, height / 24f)
        when (tab) {
            Tab.STATUS -> {
                canvas.drawArc(2f, 4f, 22f, 24f, 150f, 240f, false, pen)
                canvas.drawLine(3.4f, 19f, 20.6f, 19f, pen)
                canvas.drawLine(12f, 14f, 16.5f, 9.5f, pen)
                canvas.drawCircle(12f, 14f, 1f, pen)
            }
            Tab.HISTORY -> {
                canvas.drawArc(3f, 3f, 21f, 21f, 200f, 310f, false, pen)
                canvas.drawLine(3f, 5f, 3f, 10f, pen)
                canvas.drawLine(3f, 10f, 8f, 10f, pen)
                canvas.drawLine(12f, 7f, 12f, 12f, pen)
                canvas.drawLine(12f, 12f, 15.5f, 14f, pen)
            }
            Tab.MILEAGE -> {
                canvas.drawLine(4f, 20f, 21f, 20f, pen)
                canvas.drawLine(6f, 16f, 6f, 11f, pen)
                canvas.drawLine(12f, 16f, 12f, 7f, pen)
                canvas.drawLine(18f, 16f, 18f, 3f, pen)
            }
            Tab.SETTINGS -> for (i in 0..2) {
                val y = 5f + i * 7f
                val x = if (i == 1) 16f else 8f
                canvas.drawLine(3f, y, x - 2f, y, pen)
                canvas.drawLine(x + 2f, y, 21f, y, pen)
                canvas.drawCircle(x, y, 2f, pen)
            }
        }
        canvas.restore()
    }
}
