package ua.playauto

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ReceiptOcrTest {
    @Test fun syntheticCorpusThroughRealBundledOcr() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val assets = instrumentation.context.assets
        val ocr = LocalReceiptOcr(context)
        val models = File(context.noBackupFilesDir, "tesseract-4.1.0-fast/tessdata")
        Log.i(TAG, "Cold model setup: ${!models.exists()}")
        val expected = listOf(
            listOf("okko", "OKKO", "20.5", "1600"), listOf("wog", "WOG", "29.5", "2300"),
            listOf("upg", "UPG", "10", "790"), listOf("socar", "SOCAR", "25", "1880"),
            listOf("brsm", "BRSM", "30", "1050"), listOf("other", "North Road", "10", "18.5")
        )
        for ((name, station, liters, paid) in expected) {
            val text = assets.open("receipts/$name.txt").bufferedReader().use { it.readText() }
            val file = File(context.cacheDir, "ocr-test-$name.png")
            render(text, file)
            val baseline = Debug.getPss()
            val peak = AtomicLong(baseline)
            val running = AtomicBoolean(true)
            val sampler = thread(name = "receipt-pss", isDaemon = true) {
                while (running.get()) {
                    peak.accumulateAndGet(Debug.getPss(), ::maxOf)
                    SystemClock.sleep(40)
                }
            }
            val start = SystemClock.elapsedRealtime()
            val recognized = try { ocr.recognize(file) } finally {
                running.set(false)
                sampler.join()
                file.delete()
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            val draft = ReceiptParser.parse(recognized)
            Log.i(TAG, "$name elapsedMs=$elapsed baselinePssKiB=$baseline peakPssKiB=${peak.get()} " +
                "station=${draft.station} liters=${draft.liters} paid=${draft.paid}")
            assertEquals("$name OCR:\n$recognized", station, draft.station)
            assertEquals("$name OCR:\n$recognized", liters, draft.liters)
            assertEquals("$name OCR:\n$recognized", paid, draft.paid)
        }
        assertTrue(File(models, "ukr.traineddata").length() > 0)
        assertTrue(File(models, "eng.traineddata").length() > 0)
        val blank = File(context.cacheDir, "ocr-test-blank.png")
        try {
            render("", blank)
            val unspecified = ReceiptParser.parse(ocr.recognize(blank))
            assertEquals(null, unspecified.station)
            assertEquals(null, unspecified.liters)
            assertEquals(null, unspecified.paid)
            assertTrue(unspecified.warnings.isNotEmpty())
        } finally { blank.delete() }
    }

    private fun render(text: String, file: File) {
        val lines = text.lines().filter(String::isNotBlank)
        val bitmap = Bitmap.createBitmap(1100, 90 + lines.size * 68, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 48f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            }
            lines.forEachIndexed { index, line -> canvas.drawText(line, 45f, 65f + index * 68f, paint) }
            file.outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object { const val TAG = "PlayAutoOcrTest" }
}
