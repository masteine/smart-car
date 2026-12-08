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
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class MaintenanceUiTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as PlayApp
    private val args = InstrumentationRegistry.getArguments()

    private fun offline() {
        val resolver = app.contentResolver
        val offline = Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
            Settings.Global.getInt(resolver, "wifi_on", 0) == 0
        if (args.getString("m4Offline") == "true") assertTrue("Expected isolated offline emulator", offline)
        else assumeTrue("Offline isolated profile only", offline)
        assumeTrue("No configured adapter", app.settings.elm.isEmpty())
    }

    @Test fun maintenanceCrudPartsAndPrivateImagesPdfSurviveReopening() {
        offline()
        val original = runBlocking { app.maintenance.entries().first().map { it.entry.id }.toSet() }
        val prefs = app.getSharedPreferences("maintenance_draft", Activity.MODE_PRIVATE)
        assumeTrue("Clean maintenance journal required", original.isEmpty())
        assumeTrue("Clean UI draft required", !prefs.contains("draft") && runBlocking { app.attachments.pendingMaintenance().isEmpty() })
        val photo = ReceiptFixtureProvider.uri("valid.png")
        val pdf = ReceiptFixtureProvider.uri("valid.pdf")
        val permission = Intent.FLAG_GRANT_READ_URI_PERMISSION
        listOf(photo, pdf).forEach { inst.context.grantUriPermission(app.packageName, it, permission) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                await(scenario, "receipt drafts checked") { !it.receipts.active }
                tap(scenario, "Додати запис ТО")
                await(scenario, "maintenance entry form") { it.formField("Назва роботи") != null }
                scenario.onActivity {
                    it.formField("Дата (РРРР-ММ-ДД)")!!.setText("2025-02-01")
                    it.formField("Пробіг ТО, км")!!.setText("100000")
                    it.formField("Назва роботи")!!.setText("M4 Test Service")
                    it.formField("Вартість роботи")!!.setText("100,01")
                    it.formField("СТО")!!.setText("M4 Test Garage")
                    it.formField("Коментар")!!.setText("M4 offline")
                }
                tapDialog(scenario, "Додати запчастину")
                tapDialog(scenario, "Додати запчастину")
                scenario.onActivity {
                    val fields = it.dialogViews().filterIsInstance<EditText>()
                    fields.filter { field -> field.contentDescription == "Назва запчастини" }.toList().let { rows ->
                        rows[0].setText("Фільтр 1"); rows[1].setText("Фільтр 2")
                    }
                    fields.filter { field -> field.contentDescription == "Виробник запчастини" }.toList().let { rows ->
                        rows[0].setText("M4 Maker A"); rows[1].setText("M4 Maker B")
                    }
                    fields.filter { field -> field.contentDescription == "Вартість запчастини" }.toList().let { rows ->
                        rows[0].setText("40,05"); rows[1].setText("20,10")
                    }
                    assertTrue(it.dialogTexts().any { text -> normalized(text.text) == "Загалом: 160,16 UAH" })
                }
                pick(scenario, photo, 1)
                pick(scenario, pdf, 2)
                assertTrue(runBlocking { app.attachments.pending().isEmpty() }) // no M3 ownership leak
                scenario.recreate()
                await(scenario, "private draft fields and parts restored after rotation") { activity ->
                    activity.formField("Назва роботи")?.text?.toString() == "M4 Test Service" &&
                        activity.dialogTexts().count { normalized(it.text).startsWith("Переглянути вкладення") } == 2 &&
                        activity.dialogTexts().any { normalized(it.text) == "Загалом: 160,16 UAH" }
                }
                positive(scenario)
                await(scenario, "maintenance saved") { it.mileageDialog == null }
            }

            val record = runBlocking { app.maintenance.entries().first().single { it.entry.id !in original } }
            val id = record.entry.id
            assertEquals(16_016L, record.entry.totalMinor)
            assertEquals(listOf(4005L, 2010L), record.parts.map { it.costMinor })
            assertEquals(2, record.attachments.size)
            assertTrue(runBlocking { app.attachments.pendingMaintenance().isEmpty() })
            listOf(photo, pdf).forEach { inst.context.revokeUriPermission(app.packageName, it, permission) }
            val files = runBlocking { app.attachments.forMaintenance(id) }
            assertEquals(2, files.size)
            assertTrue(files.all { it.file.isFile })
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                tap(scenario, "Журнал ТО (${original.size + 1})")
                await(scenario, "saved maintenance journal reopened") { it.dialogTexts().any { v -> normalized(v.text) == "160,16 UAH" } }
                val pdfLabel = "Переглянути вкладення ${record.attachments.indexOfFirst { it.mimeType == "application/pdf" } + 1} · PDF"
                tapDialog(scenario, pdfLabel)
                await(scenario, "private PDF first page after restart") { it.previewTexts().any { v -> normalized(v.text) == "Сторінка 1 / 2" } }
                scenario.onActivity { activity -> assertTrue(activity.previewTexts().single { normalized(it.text) == "Наступна сторінка" }.performClick()) }
                await(scenario, "private PDF second page") { it.previewTexts().any { v -> normalized(v.text) == "Сторінка 2 / 2" } }
                scenario.onActivity { it.maintenance.previewDialog!!.dismiss() }
                val photoLabel = "Переглянути вкладення ${record.attachments.indexOfFirst { it.mimeType.startsWith("image/") } + 1} · фото"
                tapDialog(scenario, photoLabel)
                await(scenario, "private photo after restart") {
                    it.maintenance.previewDialog?.window?.decorView?.descendants()?.any { v -> v.contentDescription == "Зображення вкладення" } == true
                }
                scenario.onActivity { it.maintenance.previewDialog!!.dismiss() }
                tapDialog(scenario, "Редагувати запис ТО")
                await(scenario, "existing parts loaded") { it.formField("Назва роботи")?.text?.toString() == "M4 Test Service" }
                scenario.onActivity { activity ->
                    activity.dialogViews().filterIsInstance<EditText>().filter { it.contentDescription == "Вартість запчастини" }.first().setText("50,05")
                    assertTrue(activity.dialogTexts().any { normalized(it.text) == "Загалом: 170,16 UAH" })
                }
                positive(scenario)
                await(scenario, "edited maintenance saved") { it.mileageDialog == null }
                assertEquals(17_016L, runBlocking { app.maintenance.find(id)!!.entry.totalMinor })
                tap(scenario, "Журнал ТО (${original.size + 1})")
                tapDialog(scenario, "Видалити запис ТО")
                await(scenario, "delete confirmation") { it.mileageDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.text == "Видалити" }
                positive(scenario)
                await(scenario, "deleted maintenance") { it.mileageDialog == null }
            }
            assertNull(runBlocking { app.maintenance.find(id) })
            assertFalse(files.any { it.file.exists() })
        } finally {
            listOf(photo, pdf).forEach { inst.context.revokeUriPermission(app.packageName, it, permission) }
            runBlocking {
                app.maintenance.entries().first().filter { it.entry.id !in original && it.entry.title == "M4 Test Service" }
                    .forEach { app.maintenance.delete(it.entry.id) }
                app.attachments.pendingMaintenance().forEach { app.attachments.cancelMaintenance(it.id) }
            }
            prefs.edit().clear().commit()
        }
    }

    @Test fun reminderStatusesAndRecurringPlansWorkWithoutNotificationPermission() {
        offline()
        val denied = !app.reminderPermissionGranted()
        if (args.getString("m4Denied") == "true") assertTrue("Expected denied notifications", denied)
        val originalPlans = runBlocking { app.reminders.plans().first().map { it.id }.toSet() }
        assumeTrue("Clean reminder journal required", originalPlans.isEmpty())
        val originalReadings = runBlocking { app.mileage.readings().first() }
        val zone = ZoneId.of(runBlocking { app.mileage.vehicle().first().zoneId })
        val today = LocalDate.now(zone)
        val initial = ReminderRules.latestMeters(originalReadings) ?: 100_000_000L
        try {
            if (ReminderRules.latestMeters(originalReadings) == null) runBlocking { app.mileage.save(System.currentTimeMillis(), initial) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                if (denied) await(scenario, "permission-independent status section") {
                    it.mainTexts().any { text -> normalized(text.text).startsWith("Сповіщення вимкнені.") }
                }
                tap(scenario, "Додати план ТО")
                await(scenario, "date plan form") { it.formField("Назва плану") != null }
                scenario.onActivity {
                    it.formField("Назва плану")!!.setText("M4 Test Date")
                    it.formField("Дата наступного ТО")!!.setText(today.minusDays(1).toString())
                    it.formField("Інтервал, днів")!!.setText("30")
                }
                positive(scenario)
                await(scenario, "date overdue displayed") { it.mainTexts().any { text -> normalized(text.text) == ReminderStatus.OVERDUE.label } }
                tap(scenario, "Додати план ТО")
                await(scenario, "distance plan form") { it.formField("Назва плану") != null }
                scenario.onActivity {
                    it.formField("Назва плану")!!.setText("M4 Test Distance")
                    it.dialogViews().filterIsInstance<Spinner>().single { spinner -> spinner.contentDescription == "Термін ТО" }.setSelection(1)
                    it.formField("Одометр наступного ТО, км")!!.setText(((initial + 700_000L) / 1000L).toString())
                    it.formField("Інтервал, км")!!.setText("5000")
                }
                positive(scenario)
                await(scenario, "distance plan saved") { it.mainTexts().any { text -> normalized(text.text) == "M4 Test Distance" } }
                val plan = runBlocking { app.reminders.plans().first().single { it.title == "M4 Test Distance" } }
                val due = requireNotNull(plan.dueMeters)
                SystemClock.sleep(20)
                runBlocking { app.mileage.save(System.currentTimeMillis(), due - 400_000L) }
                await(scenario, "new actual odometer shows near threshold") { it.mainTexts().any { text -> normalized(text.text) == ReminderStatus.UPCOMING.label } }
                SystemClock.sleep(20)
                runBlocking { app.mileage.save(System.currentTimeMillis(), due) }
                await(scenario, "new actual odometer shows due threshold") { it.mainTexts().any { text -> normalized(text.text) == ReminderStatus.DUE.label } }
                if (denied) assertFalse(runBlocking { app.reminders.plans().first().single { it.id == plan.id }.notified })
                val plans = runBlocking { app.reminders.plans().first().filter { it.id !in originalPlans } }
                // Both newly created plans are displayed in their stable ID order.
                val all = runBlocking { app.reminders.plans().first() }
                val dateIndex = all.indexOfFirst { it.title == "M4 Test Date" }
                val distanceIndex = all.indexOfFirst { it.title == "M4 Test Distance" }
                finish(scenario, dateIndex)
                finish(scenario, distanceIndex)
                val completed = runBlocking { app.reminders.plans().first().filter { row -> plans.any { it.id == row.id } } }
                assertEquals(today.plusDays(30).toEpochDay(), completed.single { it.title == "M4 Test Date" }.dueEpochDay)
                assertEquals(due + 5_000_000L, completed.single { it.title == "M4 Test Distance" }.dueMeters)
                scenario.recreate()
                await(scenario, "plans restored after recreation") { activity ->
                    activity.mainTexts().any { normalized(it.text) == "M4 Test Distance" } &&
                        activity.mainTexts().count { normalized(it.text) == ReminderStatus.OK.label } >= 2
                }
            }
        } finally {
            runBlocking {
                app.reminders.plans().first().filter { it.id !in originalPlans }.forEach { app.reminders.delete(it.id) }
                val original = originalReadings.map { it.id }.toSet()
                app.mileage.readings().first().filter { it.id !in original }.forEach { app.mileage.delete(it.id) }
            }
        }
    }

    private fun finish(scenario: ActivityScenario<MainActivity>, index: Int) {
        scenario.onActivity { activity ->
            assertTrue(activity.mainTexts().filter { normalized(it.text) == "Позначити виконаним" }.toList()[index].performClick())
        }
        positive(scenario)
        await(scenario, "recurrence saved") { it.mileageDialog == null }
    }

    private fun pick(scenario: ActivityScenario<MainActivity>, uri: android.net.Uri, count: Int) {
        val filter = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); addDataType("*/*")
        }
        val monitor = inst.addMonitor(filter, Instrumentation.ActivityResult(Activity.RESULT_OK,
            Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)), true)
        try {
            tapDialog(scenario, "Прикріпити фото або документ")
            await(scenario, "private document staged") { activity ->
                activity.dialogTexts().count { normalized(it.text).startsWith("Переглянути вкладення") } == count
            }
            assertTrue(monitor.hits > 0)
        } finally { inst.removeMonitor(monitor) }
    }

    private fun positive(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { assertTrue(requireNotNull(it.mileageDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()) }
    }

    private fun tap(scenario: ActivityScenario<MainActivity>, label: String) {
        fun MainActivity.target(): View? = mainTexts().filter { normalized(it.text) == label }.firstNotNullOfOrNull { text ->
            generateSequence(text as View?) { node -> node.parent as? View }.firstOrNull { it.isClickable && it.isEnabled }
        }
        await(scenario, "action $label") { it.target() != null }
        scenario.onActivity { assertTrue(it.target()!!.performClick()) }
    }

    private fun tapDialog(scenario: ActivityScenario<MainActivity>, label: String) {
        await(scenario, "dialog action $label") { activity -> activity.dialogTexts().any { normalized(it.text) == label && it.isClickable } }
        scenario.onActivity { activity -> assertTrue(activity.dialogTexts().first { normalized(it.text) == label && it.isClickable }.performClick()) }
    }

    private fun await(scenario: ActivityScenario<MainActivity>, description: String, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        do {
            var met = false
            scenario.onActivity { met = condition(it) }
            if (met) return
            SystemClock.sleep(40L)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private fun MainActivity.formField(label: String) = dialogViews().filterIsInstance<EditText>().singleOrNull { it.contentDescription == label }
    private fun MainActivity.dialogViews() = mileageDialog?.window?.decorView?.descendants() ?: emptySequence()
    private fun MainActivity.dialogTexts() = dialogViews().filterIsInstance<TextView>()
    private fun MainActivity.previewTexts() = maintenance.previewDialog?.window?.decorView?.descendants()?.filterIsInstance<TextView>() ?: emptySequence()
    private fun MainActivity.mainTexts() = window.decorView.descendants().filterIsInstance<TextView>()
    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
    }
    private fun normalized(value: CharSequence) = value.toString().replace('\u00A0', ' ').replace('\u202F', ' ')
}
