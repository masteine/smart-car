package ua.playauto

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProfileDataUiTest {
    @Test fun settingsUseSystemDocumentsAndCancellationLeavesTheScreenReady() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.show(Tab.SETTINGS) }
            for ((label, mime, suffix) in listOf(
                Triple("Експортувати CSV (ZIP)", "application/zip", "-CSV.zip"),
                Triple("Експортувати JSON", "application/json", "-export.json"),
                Triple("Створити резервну копію", "application/zip", "-backup.zip"),
                Triple("Відновити з резервної копії", "*/*", null)
            )) {
                var startedIntent: Intent? = null
                val monitor = object : Instrumentation.ActivityMonitor() {
                    override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                        if (intent.action !in setOf(Intent.ACTION_CREATE_DOCUMENT, Intent.ACTION_OPEN_DOCUMENT)) return null
                        startedIntent = Intent(intent)
                        return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                    }
                }
                instrumentation.addMonitor(monitor)
                try {
                    scenario.onActivity { activity ->
                        assertTrue(activity.window.decorView.textViews().single { it.text.toString() == label }
                            .performClick())
                        assertNotNull(startedIntent)
                    }
                    val intent = checkNotNull(startedIntent)
                    assertEquals(mime, intent.type)
                    assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                    if (suffix == null) {
                        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                    } else {
                        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
                        assertTrue(intent.getStringExtra(Intent.EXTRA_TITLE)?.endsWith(suffix) == true)
                        assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
                    }
                    val deadline = SystemClock.elapsedRealtime() + 3_000
                    var active = true
                    while (active && SystemClock.elapsedRealtime() < deadline) {
                        scenario.onActivity { active = it.profileFiles.active }
                        if (active) SystemClock.sleep(20)
                    }
                    assertFalse("Cancel should release the picker for $label", active)
                } finally {
                    instrumentation.removeMonitor(monitor)
                }
            }
        }
    }

    private fun View.textViews(): Sequence<TextView> = sequence {
        if (this@textViews is TextView) yield(this@textViews)
        if (this@textViews is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).textViews())
        }
    }
}
