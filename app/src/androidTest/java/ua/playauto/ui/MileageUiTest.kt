package ua.playauto

import android.app.AlertDialog
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MileageUiTest {
    @Test fun offlineNavigationManualHistoryAndCustomPeriodSurviveActivityReopening() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as PlayApp
        val resolver = app.contentResolver
        val offline = Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
            Settings.Global.getInt(resolver, "bluetooth_on", 0) in setOf(0, 2) &&
            Settings.Global.getInt(resolver, "wifi_on", 0) == 0
        val offlineMessage = "Requires an isolated emulator in airplane mode with Wi-Fi and Bluetooth disabled"
        if (InstrumentationRegistry.getArguments().getString("m1Offline") == "true") {
            assertTrue(offlineMessage, offline)
        } else {
            assumeTrue(offlineMessage, offline)
        }
        val original = runBlocking { app.mileage.readings().first() }
        // Never touch a real profile with existing mileage data. Dedicated test APK/state only.
        assumeTrue("Requires a clean odometer journal", original.isEmpty())
        assumeTrue("Requires no configured ELM adapter", app.settings.elm.isEmpty())
        val zone = ZoneId.of(runBlocking { app.mileage.vehicle().first().zoneId })
        val january31 = LocalDate.of(2025, 1, 31)
        fun utc(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val fixtureTimes = (0L..2L).map { utc(january31.plusDays(it)) }.toSet()

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                awaitUi(scenario, "empty journal") { it.hasText("Показників поки немає. Два фактичні показники визначають пробіг між ними.") }
                assertRow(scenario, "Пробіг за цей місяць", "Немає даних")
                add(scenario, "2025-01-31", "100000")
                awaitUi(scenario, "first reading") { it.hasText("Ручний показник") }
                add(scenario, "2025-02-02", "100040")
                awaitUi(scenario, "second reading") { it.hasText("100 040 км") }

                // The actual form surfaces and retains a validation error without committing.
                tap(scenario, "Додати показник")
                setReadingFields(scenario, "2025-02-01", "99999")
                dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
                awaitUi(scenario, "inline validation error") { activity ->
                    activity.mileageDialog?.window?.decorView?.hasText("Показник менший за попередній.") == true
                }
                dialogClick(scenario, AlertDialog.BUTTON_NEGATIVE)

                chooseDay(scenario, "2025-01-31")
                assertRow(scenario, "Довільний період", "20 км")
                awaitUi(scenario, "interpolation and full coverage") { activity ->
                    activity.texts().any { normalized(it.text).contains("Повне покриття: 100%") &&
                        normalized(it.text).contains("Оцінка за часом") }
                }
                tap(scenario, "Редагувати") // Newest history row.
                scenario.onActivity { activity ->
                    val field = activity.dialogField("Одометр, км")
                    assertEquals("100040", field.text.toString())
                    field.setText("100060")
                }
                dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
                assertRow(scenario, "Довільний період", "30 км")
                scenario.recreate()
                assertRow(scenario, "Довільний період", "30 км")
                awaitUi(scenario, "edited reading survives recreation") { it.hasText("100 060 км") }
            }

            ActivityScenario.launch(MainActivity::class.java).use { reopened ->
                tap(reopened, "Статистика")
                awaitUi(reopened, "edited reading survives a new activity") { it.hasText("100 060 км") }
                chooseDay(reopened, "2025-01-31")
                assertRow(reopened, "Довільний період", "30 км")
                tap(reopened, "Видалити")
                dialogClick(reopened, AlertDialog.BUTTON_POSITIVE)
                assertRow(reopened, "Довільний період", "Немає даних")
                awaitUi(reopened, "only oldest reading survives") { !it.hasText("100 060 км") && it.hasText("100 000 км") }
                tap(reopened, "Видалити")
                dialogClick(reopened, AlertDialog.BUTTON_POSITIVE)
                awaitUi(reopened, "history becomes empty") { it.hasText("Показників поки немає. Два фактичні показники визначають пробіг між ними.") }
            }
            assertEquals(original, runBlocking { app.mileage.readings().first() })
        } finally {
            // A failed UI assertion must not leave behind any of this scenario's test rows.
            runBlocking {
                app.mileage.readings().first().filter { it.measuredAtUtc in fixtureTimes && it.source == MileageSource.MANUAL }
                    .forEach { app.mileage.delete(it.id) }
            }
        }
    }

    @Test fun tripDetailsAndPeriodUseTelemetryAfterReopening() {
        assumeTrue("Requires an isolated M5 test profile", InstrumentationRegistry.getArguments().getString("m5Offline") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PlayApp
        assumeTrue(runBlocking { app.repo.history().first().isEmpty() && app.mileage.readings().first().isEmpty() })
        val zone = ZoneId.of(runBlocking { app.mileage.vehicle().first().zoneId })
        val day = LocalDate.of(2025, 2, 5)
        val utc = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val id = runBlocking {
            val tripId = app.repo.begin(utc, "manual", Pid.SPEED, 36.0)
            app.repo.sample(tripId, 0, Pid.RPM, 900.0)
            app.repo.sample(tripId, 0, Pid.TEMP, 40.0)
            app.repo.sample(tripId, 2_000, Pid.RPM, 900.0)
            app.repo.sample(tripId, 2_000, Pid.SPEED, 36.0)
            app.repo.finish(tripId, "stop")
            tripId
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Історія")
                tap(scenario, localTime(utc, "d MMMM yyyy · HH:mm:ss"))
                assertRow(scenario, "Відстань за швидкістю", "0,02 км")
                assertRow(scenario, "Середня швидкість", "36 км/год")
                assertRow(scenario, "Початкова температура рідини", "40 °C")
                assertRow(scenario, "Холодний запуск", "Так")
                assertRow(scenario, "Коротка поїздка", "Так")
                assertRow(scenario, "Холостий хід", "00:00:00")
                tap(scenario, "Статистика")
                chooseDay(scenario, day.toString())
                assertRow(scenario, "Довільний період", "0,02 км")
                assertRow(scenario, "Середня відома відстань", "0,02 км")
                assertRow(scenario, "Холодні запуски", "1 · визначено 1 із 1")
                assertRow(scenario, "Мотогодини", "00:00:02")
                scenario.recreate()
                assertRow(scenario, "Середня відома відстань", "0,02 км")
            }
        } finally {
            runBlocking { app.repo.delete(id) }
        }
    }

    private fun add(scenario: ActivityScenario<MainActivity>, day: String, km: String) {
        tap(scenario, "Додати показник")
        setReadingFields(scenario, day, km)
        dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
        awaitUi(scenario, "reading form closed after save") { it.mileageDialog == null }
    }

    private fun setReadingFields(scenario: ActivityScenario<MainActivity>, day: String, km: String) {
        scenario.onActivity { activity ->
            activity.dialogField("Дата (РРРР-ММ-ДД)").setText(day)
            activity.dialogField("Час (ГГ:ХХ[:СС])").setText("00:00:00")
            activity.dialogField("Одометр, км").setText(km)
        }
    }

    private fun chooseDay(scenario: ActivityScenario<MainActivity>, day: String) {
        tap(scenario, "Вибрати період")
        scenario.onActivity { activity ->
            activity.dialogField("Початок (РРРР-ММ-ДД)").setText(day)
            activity.dialogField("Кінець (РРРР-ММ-ДД)").setText(day)
        }
        dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
        awaitUi(scenario, "selected calendar dates") { it.hasText("$day — $day (включно)") }
    }

    private fun dialogClick(scenario: ActivityScenario<MainActivity>, which: Int) {
        scenario.onActivity { activity ->
            val button = requireNotNull(activity.mileageDialog).getButton(which)
            assertTrue(button.performClick())
        }
    }

    private fun MainActivity.dialogField(label: String): EditText =
        requireNotNull(mileageDialog?.window?.decorView).descendants().filterIsInstance<EditText>()
            .single { it.contentDescription == label }

    private fun tap(scenario: ActivityScenario<MainActivity>, label: String) {
        fun MainActivity.target(): View? = texts().filter { normalized(it.text) == label }
            .firstNotNullOfOrNull { text ->
                generateSequence(text as View?) { node -> node.parent as? View }
                    .firstOrNull { it.isClickable && it.isEnabled }
            }
        awaitUi(scenario, "action $label") { it.target() != null }
        scenario.onActivity { assertTrue(requireNotNull(it.target()).performClick()) }
    }

    private fun assertRow(scenario: ActivityScenario<MainActivity>, label: String, expected: String) {
        awaitUi(scenario, "$label = $expected") { activity ->
            activity.texts().filter { normalized(it.text) == label }.any { text ->
                (text.parent as? ViewGroup)?.descendants()?.filterIsInstance<TextView>()
                    ?.any { it !== text && normalized(it.text) == expected } == true
            }
        }
    }

    private fun awaitUi(scenario: ActivityScenario<MainActivity>, description: String, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        do {
            var met = false
            scenario.onActivity { met = condition(it) }
            if (met) return
            SystemClock.sleep(40L)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }

    private fun MainActivity.texts() = window.decorView.descendants().filterIsInstance<TextView>()
    private fun MainActivity.hasText(expected: String) = window.decorView.hasText(expected)
    private fun View.hasText(expected: String) = descendants().filterIsInstance<TextView>().any { normalized(it.text) == expected }
    private fun normalized(value: CharSequence) = value.toString().replace('\u00A0', ' ').replace('\u202F', ' ')
}
