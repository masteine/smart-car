package ua.playauto

import android.app.AlertDialog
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

internal fun Spinner.choose(label: String) {
    setSelection((0 until count).single { getItemAtPosition(it) == label })
}

@RunWith(AndroidJUnit4::class)
class FuelUiTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as PlayApp

    @Test fun offlineFuelCrudFiltersAndChartsSurviveReopening() {
        val resolver = app.contentResolver
        val offline = Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
            Settings.Global.getInt(resolver, "wifi_on", 0) == 0 &&
            Settings.Global.getInt(resolver, "bluetooth_on", 0) in setOf(0, 2)
        val args = InstrumentationRegistry.getArguments()
        if (args.getString("m2Offline") == "true") assertTrue("Expected offline test emulator", offline)
        else assumeTrue("Offline test emulator only", offline)
        assumeTrue("No configured adapter", app.settings.elm.isEmpty())

        // The optional phases run from separate instrumentation processes on a dedicated AVD.
        val phase = args.getString("m2Cold")
        val starting = runBlocking { app.fuel.entries().first() }
        val readings = runBlocking { app.mileage.readings().first() }
        if (phase == "final") {
            assertEquals("OKKO", starting.single().station)
            assertEquals(159_999L, starting.single().paidMinor)
            assertEquals(2, readings.size)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                choosePeriod(scenario)
                assertRow(scenario, "Придбано пального", "20,5 л")
                assertRow(scenario, "Витрати · UAH", "1 599,99 UAH")
                assertRow(scenario, "Довільний період", "40 км")
                assertRow(scenario, "2025-02", "Немає даних")
            }
            return
        }
        if (phase == "verify") {
            assertEquals(listOf("BRSM", "OKKO"), starting.map { it.station })
            assertEquals(2, readings.size)
        } else {
            assumeTrue("A clean fuel and odometer profile is required", starting.isEmpty() && readings.isEmpty())
        }

        try {
            if (phase != "verify") {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    tap(scenario, "Статистика")
                    choosePeriod(scenario)
                    add(scenario, "2025-01-31", "OKKO", "20,5", "1600,00", "40", "100000")
                    add(scenario, "2025-02-01", "БРСМ-Нафта", "29,5", "2300,00", "0", "100040")
                    assertTotals(scenario, "3 900,00 UAH", "78,00 UAH/л")
                    assertRow(scenario, "Довільний період", "40 км")
                    awaitUi(scenario, "monthly charts") { activity ->
                        activity.hasText("Пробіг за місяцями") && activity.hasText("Витрати на пальне за місяцями") &&
                            activity.texts().count { normalized(it.text) == "2025-01" } >= 2 &&
                            activity.texts().count { normalized(it.text) == "2025-02" } >= 2
                    }
                    assertRow(scenario, "2025-01", "1 600,00 UAH")
                    assertRow(scenario, "2025-02", "2 300,00 UAH")
                    assertRow(scenario, "2025-01", "40 км")
                    assertRow(scenario, "2025-02", "Немає даних")
                    assertEquals(2, runBlocking { app.mileage.readings().first().size })
                    assertTrue(runBlocking { app.fuel.entries().first().all { it.odometerReadingId != null } })
                    scenario.recreate()
                    assertTotals(scenario, "3 900,00 UAH", "78,00 UAH/л")
                }
                if (phase == "create") return
            }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                choosePeriod(scenario)
                assertTotals(scenario, "3 900,00 UAH", "78,00 UAH/л")
                tap(scenario, "Редагувати заправку")
                scenario.onActivity { activity ->
                    assertEquals("БРСМ-Нафта", activity.selector("АЗС").selectedItem)
                    assertEquals("А-95", activity.selector("Тип пального").selectedItem)
                    activity.field("Сплачено").setText("2200")
                }
                dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
                awaitUi(scenario, "edit saved") { it.mileageDialog == null }
                assertTotals(scenario, "3 800,00 UAH", "76,00 UAH/л")
                assertRow(scenario, "2025-02", "2 200,00 UAH")
                tap(scenario, "Видалити заправку")
                dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
                awaitUi(scenario, "delete saved") { it.mileageDialog == null }
                assertRow(scenario, "Придбано пального", "20,5 л")
                assertRow(scenario, "Витрати · UAH", "1 600,00 UAH")
                awaitUi(scenario, "deleted expense removed from graph") { activity ->
                    !activity.hasText("2 200,00 UAH") && activity.hasText("2025-02")
                }
                assertRow(scenario, "Довільний період", "40 км")
                val entries = runBlocking { app.fuel.entries().first() }
                assertEquals("OKKO", entries.single().station)
                assertEquals("А-95", entries.single().fuelType)
                assertEquals(2, runBlocking { app.mileage.readings().first().size })
                tap(scenario, "Цей місяць")
                assertRow(scenario, "Придбано пального", "Немає даних")
                tap(scenario, "Минулий місяць")
                assertRow(scenario, "Пробіг за минулий місяць", "Немає даних")
                assertRow(scenario, "Придбано пального", "Немає даних")
                choosePeriod(scenario)
                assertRow(scenario, "Витрати · UAH", "1 600,00 UAH")
                if (phase == "verify") {
                    // Persist an edit to the surviving record as well so the final independent
                    // process proves both the edit and deletion, not just deletion.
                    tap(scenario, "Редагувати заправку")
                    scenario.onActivity { it.field("Сплачено").setText("1599,99") }
                    dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
                    awaitUi(scenario, "surviving edit saved") { it.mileageDialog == null }
                    assertRow(scenario, "Витрати · UAH", "1 599,99 UAH")
                }
            }
        } finally {
            if (phase == null) runBlocking {
                app.fuel.entries().first().filter { it.comment == "M2 offline" }.forEach { app.fuel.delete(it.id) }
                app.mileage.readings().first().filter { it.id !in readings.map { row -> row.id } }
                    .forEach { app.mileage.delete(it.id) }
            }
        }
    }

    private fun add(scenario: ActivityScenario<MainActivity>, day: String, station: String, ml: String,
                    paid: String, discount: String, km: String) {
        tap(scenario, "Додати заправку")
        scenario.onActivity { activity ->
            val dialog = requireNotNull(activity.mileageDialog?.window?.decorView)
            val confirm = dialog.descendants().filterIsInstance<CheckBox>()
                .single { normalized(it.text) == "Підтвердити показник одометра" }
            assertTrue(activity.field("Одометр, км").text.isBlank())
            assertFalse(confirm.isChecked)
            assertFalse(dialog.descendants().filterIsInstance<TextView>().any {
                it.isShown && normalized(it.text) == "З OBD2"
            })
            val stationSelect = activity.selector("АЗС")
            val fuelSelect = activity.selector("Тип пального")
            assertEquals(listOf("Виберіть АЗС", "BVS", "Автотранс", "OKKO", "WOG", "БРСМ-Нафта"),
                (0 until stationSelect.count).map(stationSelect::getItemAtPosition))
            assertEquals("Виберіть АЗС", stationSelect.selectedItem)
            assertEquals("Виберіть тип пального", fuelSelect.selectedItem)
            stationSelect.choose(station)
            fuelSelect.choose("А-95")
            mapOf("Дата (РРРР-ММ-ДД)" to day, "Час (ГГ:ХХ[:СС])" to "00:00:00",
                "Літри" to ml, "Ціна за літр" to "80", "Сплачено" to paid,
                "Знижка" to discount, "Валюта (ISO 4217)" to "UAH", "Одометр, км" to km,
                "Коментар" to "M2 offline").forEach { (label, value) -> activity.field(label).setText(value) }
            confirm.isChecked = true
        }
        dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
        awaitUi(scenario, "fuel form closed after save") { it.mileageDialog == null }
    }

    private fun choosePeriod(scenario: ActivityScenario<MainActivity>) {
        tap(scenario, "Вибрати період")
        scenario.onActivity {
            it.field("Початок (РРРР-ММ-ДД)").setText("2025-01-31")
            it.field("Кінець (РРРР-ММ-ДД)").setText("2025-02-01")
        }
        dialogClick(scenario, AlertDialog.BUTTON_POSITIVE)
        awaitUi(scenario, "selected period") { it.hasText("2025-01-31 — 2025-02-01 (включно)") }
    }

    private fun assertTotals(scenario: ActivityScenario<MainActivity>, paid: String, price: String) {
        assertRow(scenario, "Придбано пального", "50 л")
        assertRow(scenario, "Витрати · UAH", paid)
        assertRow(scenario, "Фактична ціна · UAH", price)
    }

    private fun dialogClick(scenario: ActivityScenario<MainActivity>, which: Int) {
        scenario.onActivity { assertTrue(requireNotNull(it.mileageDialog).getButton(which).performClick()) }
    }

    private fun MainActivity.field(label: String): EditText = requireNotNull(mileageDialog?.window?.decorView)
        .descendants().filterIsInstance<EditText>().single { it.contentDescription == label }

    private fun MainActivity.selector(label: String): Spinner = requireNotNull(mileageDialog?.window?.decorView)
        .descendants().filterIsInstance<Spinner>().single { it.contentDescription == label }

    private fun tap(scenario: ActivityScenario<MainActivity>, label: String) {
        fun MainActivity.target(): View? = texts().filter { normalized(it.text) == label }.firstNotNullOfOrNull { text ->
            generateSequence(text as View?) { node -> node.parent as? View }.firstOrNull { it.isClickable && it.isEnabled }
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
        val deadline = SystemClock.elapsedRealtime() + 15_000L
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
        if (this@descendants is ViewGroup) for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
    }

    private fun MainActivity.texts() = window.decorView.descendants().filterIsInstance<TextView>()
    private fun MainActivity.hasText(expected: String) = texts().any { normalized(it.text) == expected }
    private fun normalized(value: CharSequence) = value.toString().replace('\u00A0', ' ').replace('\u202F', ' ')
}
