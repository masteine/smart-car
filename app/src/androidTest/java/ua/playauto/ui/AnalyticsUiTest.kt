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
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AnalyticsUiTest {
    @Test fun filtersFuelCyclesGoalsAndAnnualReportWorkOffline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Requires the isolated M6 test profile",
            InstrumentationRegistry.getArguments().getString("m6Offline") == "true")
        val app = instrumentation.targetContext.applicationContext as PlayApp
        val resolver = app.contentResolver
        assertTrue("Requires airplane mode with Wi-Fi and Bluetooth disabled",
            Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
                Settings.Global.getInt(resolver, "wifi_on", 0) == 0 &&
                Settings.Global.getInt(resolver, "bluetooth_on", 0) in setOf(0, 2))
        assertTrue("Requires a clean analytics profile with no adapter", runBlocking {
            app.settings.elm.isEmpty() && app.mileage.readings().first().isEmpty() &&
                app.fuel.entries().first().isEmpty() && app.maintenance.entries().first().isEmpty() &&
                app.goals.goals().first().isEmpty() && app.repo.history().first().isEmpty()
        })

        val zone = ZoneId.of(runBlocking { app.mileage.vehicle().first().zoneId })
        val today = LocalDate.now(zone)
        val month = YearMonth.from(today)
        val previousMonth = month.minusMonths(1)
        val priorYear = today.year - 1
        val first = LocalDate.of(priorYear, 2, 27)
        val last = LocalDate.of(priorYear, 3, 6)
        val anchorTimes = setOf(first, LocalDate.of(priorYear, 3, 4)).map { utc(it, zone) }.toSet()
        val fuelIds = mutableListOf<Long>()
        var serviceId: Long? = null
        try {
            runBlocking {
                suspend fun saveFuel(day: LocalDate, liters: Long, meters: Long? = null) {
                    fuelIds += app.fuel.save(FuelEntry(
                        measuredAtUtc = utc(day, zone), station = "M6 synthetic", fuelType = "А95",
                        milliliters = liters * 1_000, nominalPriceMillis = 79_000,
                        paidMinor = liters * 7_900, currency = "UAH", odometerMeters = meters,
                        fullTank = meters != null
                    ), confirmOdometer = meters != null)
                }
                saveFuel(first, 20, 100_000_000)
                saveFuel(LocalDate.of(priorYear, 3, 1), 15)
                saveFuel(LocalDate.of(priorYear, 3, 4), 25, 100_500_000)
                saveFuel(last, 10)
                saveFuel(month.atDay(1), 5)
                serviceId = app.maintenance.save(MaintenanceEntry(
                    performedEpochDay = LocalDate.of(priorYear, 3, 5).toEpochDay(),
                    odometerMeters = 100_510_000, category = MaintenanceCategory.OIL_FILTERS,
                    title = "M6 synthetic", laborMinor = 10_000, currency = "EUR"
                ), listOf(MaintenancePart(name = "Мастило", costMinor = 5_000)), emptyList())
            }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                tap(scenario, "Статистика")
                assertRange(scenario, month.atDay(1), today)
                assertRow(scenario, "Придбано пального", "5 л")
                assertRow(scenario, "Фактична витрата пального", "Немає даних")
                tap(scenario, "Редагувати цілі місяця")
                scenario.onActivity { activity ->
                    assertEquals(month.toString(), activity.field("Місяць (РРРР-ММ)").text.toString())
                    goalFields.forEach { (label, value) -> activity.field(label).setText(value) }
                }
                submit(scenario)
                assertRow(scenario, "Ліміт пробігу", "500 км")
                assertRow(scenario, "Бюджет пального", "100,00 UAH")
                awaitUi(scenario, "fuel budget overage") { activity ->
                    activity.texts().any { normalized(it.text) == "Перевищення на 295,00 UAH" }
                }
                val goal = runBlocking { app.goals.goals().first().single() }
                assertEquals(month.atDay(1).toEpochDay(), goal.monthEpochDay)
                assertEquals("UAH", goal.currency)
                assertEquals(listOf(500_000L, 10_000L, 20_000L, 25_000L, 8_000L, 79_000L), listOf(
                    goal.mileageLimitMeters, goal.fuelBudgetMinor, goal.maintenanceBudgetMinor,
                    goal.totalBudgetMinor, goal.consumptionMillilitersPer100Km, goal.priceMillisPerLiter
                ))

                tap(scenario, "Минулий місяць")
                assertRange(scenario, previousMonth.atDay(1), previousMonth.atEndOfMonth())
                assertRow(scenario, "Придбано пального", "Немає даних")
                tap(scenario, "Останні 3 місяці")
                assertRange(scenario, month.minusMonths(2).atDay(1), today)
                assertRow(scenario, "Придбано пального", "5 л")
                tap(scenario, "Останні 6 місяців")
                assertRange(scenario, month.minusMonths(5).atDay(1), today)
                assertRow(scenario, "Придбано пального", "5 л")
                tap(scenario, "Поточний рік")
                assertRange(scenario, today.withDayOfYear(1), today)
                assertRow(scenario, "Придбано пального", "5 л")
                tap(scenario, "Весь період")
                assertRange(scenario, first, today)
                assertRow(scenario, "Придбано пального", "75 л")
                assertRow(scenario, "Фактична витрата пального", "8 л/100 км")
                tap(scenario, "Вибрати період")
                scenario.onActivity {
                    it.field("Початок (РРРР-ММ-ДД)").setText(first.toString())
                    it.field("Кінець (РРРР-ММ-ДД)").setText(last.toString())
                }
                submit(scenario)
                assertRange(scenario, first, last)
                assertRow(scenario, "Довільний період", "500 км")
                assertRow(scenario, "Придбано пального", "70 л")
                assertRow(scenario, "Фактична витрата пального", "8 л/100 км")
                assertRow(scenario, "Загальні витрати · UAH", "5 530,00 UAH")
                assertRow(scenario, "Загальні витрати · EUR", "150,00 EUR")
                awaitUi(scenario, "all seven charts") { activity ->
                    val labels = activity.texts().map { normalized(it.text) }.toSet()
                    labels.containsAll(listOf("Пробіг за місяцями", "Витрати на пальне за місяцями",
                        "Придбане пальне за місяцями", "Динаміка фактичної ціни літра",
                        "Загальні витрати за місяцями", "Розподіл витрат за категоріями", "Динаміка вартості кілометра"))
                }
                assertRow(scenario, "$priorYear-02", "1 580,00 UAH")
                assertRow(scenario, "$priorYear-03", "3 950,00 UAH")

                tap(scenario, "Річний фінансовий звіт")
                awaitUi(scenario, "current annual report") { activity ->
                    val labels = activity.dialogTexts().map { normalized(it.text) }.toSet()
                    "Звіт за ${today.year} рік" in labels && "${today.withDayOfYear(1)} — $today (включно)" in labels
                }
                assertRow(scenario, "Загальні витрати · UAH", "395,00 UAH", inDialog = true)
                tap(scenario, "Попередній рік")
                awaitUi(scenario, "prior annual report") { activity ->
                    activity.dialogTexts().any { normalized(it.text) == "Звіт за $priorYear рік" } &&
                        activity.dialogTexts().any { normalized(it.text) == "$priorYear-01-01 — $priorYear-12-31 (включно)" }
                }
                assertRow(scenario, "Загальні витрати · UAH", "5 530,00 UAH", inDialog = true)
                assertRow(scenario, "Загальні витрати · EUR", "150,00 EUR", inDialog = true)
                assertRow(scenario, "Пальне · UAH", "1 580,00 UAH", inDialog = true)
                assertRow(scenario, "Пальне · UAH", "3 950,00 UAH", inDialog = true)
                assertRow(scenario, "Обслуговування · EUR", "150,00 EUR", inDialog = true)
                assertRow(scenario, "Мастило та фільтри", "150,00 EUR", inDialog = true)
            }

            ActivityScenario.launch(MainActivity::class.java).use { reopened ->
                tap(reopened, "Статистика")
                assertRow(reopened, "Ліміт пробігу", "500 км")
                assertRow(reopened, "Бюджет пального", "100,00 UAH")
                tap(reopened, "Редагувати цілі місяця")
                reopened.onActivity { activity ->
                    assertEquals("UAH", activity.field("Валюта (ISO)").text.toString())
                    assertEquals("500", activity.field("Ліміт пробігу, км").text.toString())
                }
            }
        } finally {
            runBlocking {
                app.goals.delete(month)
                serviceId?.let { app.maintenance.delete(it) }
                fuelIds.forEach { app.fuel.delete(it) }
                app.mileage.readings().first().filter { it.measuredAtUtc in anchorTimes }
                    .forEach { app.mileage.delete(it.id) }
            }
        }
        assertTrue("Removed all synthetic analytics records", runBlocking {
            app.mileage.readings().first().isEmpty() && app.fuel.entries().first().isEmpty() &&
                app.maintenance.entries().first().isEmpty() && app.goals.goals().first().isEmpty()
        })
    }

    private val goalFields = mapOf("Валюта (ISO)" to "UAH", "Ліміт пробігу, км" to "500",
        "Бюджет пального" to "100", "Бюджет обслуговування" to "200", "Загальний бюджет" to "250",
        "Витрата, л/100 км" to "8", "Ціна літра" to "79")

    private fun utc(day: LocalDate, zone: ZoneId) = day.atStartOfDay(zone).toInstant().toEpochMilli()

    private fun MainActivity.field(label: String): EditText = requireNotNull(mileageDialog?.window?.decorView)
        .descendants().filterIsInstance<EditText>().single { it.contentDescription == label }

    private fun submit(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { assertTrue(requireNotNull(it.mileageDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()) }
        awaitUi(scenario, "form submission") { it.mileageDialog == null }
    }

    private fun tap(scenario: ActivityScenario<MainActivity>, label: String) {
        fun MainActivity.target(): View? = (dialogTexts() + texts()).filter { normalized(it.text) == label }
            .firstNotNullOfOrNull { text ->
                generateSequence(text as View) { it.parent as? View }.firstOrNull { it.isClickable && it.isEnabled }
            }
        awaitUi(scenario, "action $label") { it.target() != null }
        scenario.onActivity { assertTrue(requireNotNull(it.target()).performClick()) }
    }

    private fun assertRange(scenario: ActivityScenario<MainActivity>, first: LocalDate, last: LocalDate) {
        val expected = "$first — $last (включно)"
        awaitUi(scenario, expected) { activity -> activity.texts().any { normalized(it.text) == expected } }
    }

    private fun assertRow(scenario: ActivityScenario<MainActivity>, label: String, expected: String, inDialog: Boolean = false) {
        awaitUi(scenario, "$label = $expected") { activity ->
            val texts = if (inDialog) activity.dialogTexts() else activity.texts()
            texts.filter { normalized(it.text) == label }.any { text ->
                (text.parent as? ViewGroup)?.descendants()?.filterIsInstance<TextView>()
                    ?.any { it !== text && normalized(it.text) == expected } == true
            }
        }
    }

    private fun awaitUi(scenario: ActivityScenario<MainActivity>, description: String, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            var met = false
            scenario.onActivity { met = condition(it) }
            if (met) return
            SystemClock.sleep(40)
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

    private fun MainActivity.dialogTexts() = mileageDialog?.window?.decorView?.descendants()?.filterIsInstance<TextView>()
        ?: emptySequence()

    private fun normalized(value: CharSequence) = value.toString().replace('\u00A0', ' ').replace('\u202F', ' ')
}
