package ua.playauto

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiptUiTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as PlayApp
    private val uri get() = ReceiptFixtureProvider.uri("receipt-okko.png")

    @Test fun shareDraftCorrectionDuplicateAndPicker() {
        val args = InstrumentationRegistry.getArguments()
        val offline = Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
            Settings.Global.getInt(app.contentResolver, "wifi_on", 0) == 0
        if (args.getString("m3Offline") == "true") assertTrue(offline) else assumeTrue(offline)
        val phase = args.getString("m3Cold")
        val preferences = app.getSharedPreferences("receipt_draft", Activity.MODE_PRIVATE)
        if (phase == null || phase == "create") {
            assumeTrue("Clean receipt draft profile required", !preferences.contains("draft") &&
                runBlocking { app.attachments.pending().isEmpty() })
        }
        val original = runBlocking { app.fuel.entries().first().map { it.id }.toSet() }
        val permission = Intent.FLAG_GRANT_READ_URI_PERMISSION
        inst.context.grantUriPermission(app.packageName, uri, permission)
        try {
            if (phase != "resume" && phase != "fixture") {
                ActivityScenario.launch<MainActivity>(share()).use { scenario ->
                    await(scenario, "OCR confirmation form") { it.formSelector("АЗС")?.selectedItem == "OKKO" }
                    scenario.onActivity {
                        assertEquals("А-95", it.formSelector("Тип пального")?.selectedItem)
                        assertEquals("20.5", it.formField("Літри")!!.text.toString())
                        assertEquals("1600", it.formField("Сплачено")!!.text.toString())
                        it.formField("Сплачено")!!.setText("1599,99")
                        assertTrue(it.dialogTexts().any { t -> t.text.toString().contains("Прикріплено зображення") })
                    }
                    assertEquals(original, runBlocking { app.fuel.entries().first().map { it.id }.toSet() })
                    scenario.recreate()
                    await(scenario, "edited draft after rotation") { it.formField("Сплачено")?.text?.toString() == "1599,99" }
                    if (phase == "create") return
                    positive(scenario)
                    await(scenario, "confirmed receipt saved") { it.mileageDialog == null }
                }
            } else {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    await(scenario, "draft after process restart") { it.formField("Сплачено")?.text?.toString() == "1599,99" }
                    assertEquals(original, runBlocking { app.fuel.entries().first().map { it.id }.toSet() })
                    positive(scenario)
                    await(scenario, "confirmed receipt saved") { it.mileageDialog == null }
                }
            }
            val saved = runBlocking { app.fuel.entries().first().single { it.id !in original } }
            assertEquals(159_999L, saved.paidMinor)
            assertEquals(20_500L, saved.milliliters)
            inst.context.revokeUriPermission(app.packageName, uri, permission)
            val privateImage = runBlocking { app.attachments.forFuel(saved.id) }!!
            assertTrue(privateImage.file.isFile)
            assertEquals(0, runBlocking { app.attachments.pending().size })
            if (phase == "fixture") return
            inst.context.grantUriPermission(app.packageName, uri, permission)
            ActivityScenario.launch<MainActivity>(share()).use { scenario ->
                await(scenario, "second OCR draft") { it.formSelector("АЗС")?.selectedItem == "OKKO" }
                positive(scenario)
                await(scenario, "duplicate warning") {
                    it.dialogTexts().any { t -> t.text.toString().contains("Можливий дублікат") }
                }
                assertEquals(1, runBlocking { app.fuel.entries().first().count { it.id !in original } })
                scenario.onActivity {
                    it.dialogTexts().filterIsInstance<CheckBox>()
                        .single { it.text.toString() == "Підтверджую, що це окремий чек" }.isChecked = true
                }
                positive(scenario)
                await(scenario, "explicit duplicate confirmation") { it.mileageDialog == null }
            }
            assertEquals(2, runBlocking { app.fuel.entries().first().count { it.id !in original } })
            // Verify ACTION_OPEN_DOCUMENT contract with an activity result supplied by instrumentation.
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                val filter = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addDataType("image/*")
                }
                val monitor = inst.addMonitor(filter, Instrumentation.ActivityResult(Activity.RESULT_OK,
                    Intent().setData(uri).addFlags(permission)), true)
                try {
                    tap(scenario, "Імпортувати чек з фото")
                    await(scenario, "picked OCR draft") { it.formSelector("АЗС")?.selectedItem == "OKKO" }
                    assertTrue(monitor.hits > 0)
                    scenario.onActivity { it.mileageDialog!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
                    await(scenario, "cancelled form") { it.mileageDialog == null }
                } finally { inst.removeMonitor(monitor) }
                val deadline = SystemClock.elapsedRealtime() + 10_000
                while (runBlocking { app.attachments.pending().isNotEmpty() } && SystemClock.elapsedRealtime() < deadline)
                    SystemClock.sleep(100)
                assertTrue(runBlocking { app.attachments.pending().isEmpty() })
                assertEquals(2, runBlocking { app.fuel.entries().first().count { it.id !in original } })
                val cancelledMonitor = inst.addMonitor(filter, Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
                try {
                    tap(scenario, "Імпортувати чек з фото")
                    val deadline = SystemClock.elapsedRealtime() + 10_000
                    while (cancelledMonitor.hits == 0 && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
                    assertTrue(cancelledMonitor.hits > 0)
                    inst.waitForIdleSync()
                    scenario.onActivity { assertNull(it.mileageDialog) }
                    assertTrue(runBlocking { app.attachments.pending().isEmpty() })
                } finally { inst.removeMonitor(cancelledMonitor) }
                tap(scenario, "Додати заправку")
                scenario.onActivity {
                    it.formSelector("АЗС")!!.choose("WOG")
                    it.formSelector("Тип пального")!!.choose("ДП")
                    it.formField("Літри")!!.setText("12")
                    it.formField("Ціна за літр")!!.setText("80")
                    it.formField("Сплачено")!!.setText("960")
                    it.formField("Дата (РРРР-ММ-ДД)")!!.setText("2025-12-01")
                }
                val manualMonitor = inst.addMonitor(filter, Instrumentation.ActivityResult(Activity.RESULT_OK,
                    Intent().setData(uri).addFlags(permission)), true)
                try {
                    scenario.onActivity { activity ->
                        assertTrue(activity.dialogTexts().single { it.text.toString() == "Прикріпити чек вручну" }.performClick())
                    }
                    await(scenario, "manual attachment, fields not overwritten") {
                        it.formSelector("АЗС")?.selectedItem == "WOG" && it.formSelector("Тип пального")?.selectedItem == "ДП" &&
                            it.dialogTexts().any { t -> t.text.toString().contains("Прикріплено зображення") }
                    }
                    assertTrue(manualMonitor.hits > 0)
                    positive(scenario)
                    await(scenario, "same-image warning on manual attachment") {
                        it.dialogTexts().any { t -> t.text.toString().contains("Можливий дублікат") }
                    }
                    scenario.onActivity {
                        it.dialogTexts().filterIsInstance<CheckBox>()
                            .single { it.text.toString() == "Підтверджую, що це окремий чек" }.isChecked = true
                    }
                    positive(scenario)
                    await(scenario, "manual attachment saved") { it.mileageDialog == null }
                } finally { inst.removeMonitor(manualMonitor) }
                val manual = runBlocking { app.fuel.entries().first().single { it.id !in original && it.station == "WOG" } }
                assertEquals("ДП", manual.fuelType)
                assertNotNull(runBlocking { app.attachments.forFuel(manual.id) })
                scenario.onActivity { it.editFuel(java.time.ZoneId.of("UTC"), manual) }
                await(scenario, "existing attachment shown") {
                    it.dialogTexts().any { t -> t.text.toString() == "Прибрати чек" }
                }
                scenario.onActivity {
                    assertTrue(it.dialogTexts().single { t -> t.text.toString() == "Прибрати чек" }.performClick())
                }
                positive(scenario)
                await(scenario, "removed attachment") { it.mileageDialog == null }
                assertNull(runBlocking { app.attachments.forFuel(manual.id) })
            }
            // Interrupt exactly after the copy was published, before the UI stored the resulting ID.
            val unfinished = runBlocking { app.attachments.stage(uri) }
            preferences.edit().putString("draft", ReceiptSession(zone = "UTC", selecting = true,
                fields = mapOf("station" to "Recovered manual draft", "type" to "A95")).encode()).commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario, "private copy recovered after interrupted picker") {
                    it.formSelector("АЗС")?.selectedItem == "Recovered manual draft" && it.formSelector("Тип пального")?.selectedItem == "A95" &&
                        it.dialogTexts().any { t -> t.text.toString().contains("Прикріплено зображення") }
                }
                scenario.onActivity { it.mileageDialog!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
                val deadline = SystemClock.elapsedRealtime() + 10_000
                while (unfinished.file.exists() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
                assertFalse(unfinished.file.exists())
            }
        } finally {
            inst.context.revokeUriPermission(app.packageName, uri, permission)
            if (phase != "create" && phase != "fixture") runBlocking {
                app.fuel.entries().first().filter { it.id !in original }.forEach { app.fuel.delete(it.id) }
                app.attachments.pending().forEach { app.attachments.cancel(it.id) }
                preferences.edit().clear().commit()
            }
        }
    }

    private fun share() = Intent(Intent.ACTION_SEND).setClass(app, MainActivity::class.java)
        .setType("image/png").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun positive(scenario: ActivityScenario<MainActivity>) = scenario.onActivity {
        assertTrue(it.mileageDialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
    }

    private fun tap(scenario: ActivityScenario<MainActivity>, label: String) {
        fun MainActivity.target(): View? = window.decorView.children().filterIsInstance<TextView>()
            .filter { it.text.toString() == label }.firstNotNullOfOrNull { text ->
                generateSequence(text as View?) { it.parent as? View }.firstOrNull { it.isClickable && it.isEnabled }
            }
        await(scenario, label) { it.target() != null }
        scenario.onActivity { assertTrue(it.target()!!.performClick()) }
    }

    private fun await(scenario: ActivityScenario<MainActivity>, name: String, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 45_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            var met = false
            scenario.onActivity { met = condition(it) }
            if (met) return
            SystemClock.sleep(100)
        }
        fail("Timed out: $name")
    }

    private fun MainActivity.dialogViews() = mileageDialog?.window?.decorView?.children().orEmpty()
    private fun MainActivity.dialogTexts() = dialogViews().filterIsInstance<TextView>()
    private fun MainActivity.formField(label: String) =
        dialogTexts().filterIsInstance<EditText>().firstOrNull { it.contentDescription == label }
    private fun MainActivity.formSelector(label: String) =
        dialogViews().filterIsInstance<Spinner>().firstOrNull { it.contentDescription == label }
    private fun View.children(): List<View> = buildList {
        add(this@children)
        if (this@children is ViewGroup) for (i in 0 until childCount) addAll(getChildAt(i).children())
    }
}
