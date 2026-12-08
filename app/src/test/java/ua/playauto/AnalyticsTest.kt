package ua.playauto

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalyticsTest {
    private val zone = ZoneId.of("Europe/Kyiv")
    private val today = date("2026-04-11")

    @Test fun sevenFiltersAndAnnualReportShareExactSlicesAndSeparateCurrencies() {
        val a = fuel(1, "2026-02-20", liters = 30, paid = 2_370_00, full = true, meters = 100_000_000)
        val b = fuel(2, "2026-02-28", liters = 15, paid = 1_185_00)
        val c = fuel(3, "2026-03-03", liters = 25, paid = 1_975_00, full = true, meters = 100_500_000)
        val d = fuel(4, "2026-03-15", liters = 5, paid = 395_00)
        val e = fuel(5, "2026-04-05", liters = 10, paid = 1_000_00)
        val maintenance = listOf(
            service("2026-02-28", "UAH", 280_00),
            service("2026-03-04", "EUR", 50_00),
            service("2026-04-05", "EUR", 40_00)
        )
        val readings = listOf(anchor(a), anchor(c))
        val model = model(readings = readings, fuel = listOf(a, b, c, d, e), maintenance = maintenance)
        val custom = date("2026-02-28") to date("2026-03-04")
        val expected = mapOf(
            StatisticsFilter.CURRENT to Expected("2026-04-01", "2026-04-11", 10, 1_000_00, 40_00),
            StatisticsFilter.PREVIOUS to Expected("2026-03-01", "2026-03-31", 30, 2_370_00, 50_00),
            StatisticsFilter.LAST_THREE to Expected("2026-02-01", "2026-04-11", 85, 7_205_00, 90_00),
            StatisticsFilter.LAST_SIX to Expected("2025-11-01", "2026-04-11", 85, 7_205_00, 90_00),
            StatisticsFilter.YEAR to Expected("2026-01-01", "2026-04-11", 85, 7_205_00, 90_00),
            StatisticsFilter.ALL to Expected("2026-02-20", "2026-04-11", 85, 7_205_00, 90_00),
            StatisticsFilter.CUSTOM to Expected("2026-02-28", "2026-03-04", 40, 3_440_00, 50_00)
        )
        for ((filter, expectedValue) in expected) {
            val range = model.range(filter, custom)
            val report = model.snapshot(range)
            assertEquals(filter.name, AnalyticsRange(date(expectedValue.first), date(expectedValue.last)), range)
            assertDecimal((expectedValue.liters * 1_000).toString(), report.selected.fuel.totalMilliliters)
            assertEquals(mapOf("EUR" to expectedValue.eur, "UAH" to expectedValue.uah), totals(report.selected.expenses))
            assertEquals(totals(report.selected.expenses), report.months.flatMap { it.slice.expenses }
                .groupingBy { it.currency }.fold(0L) { sum, row -> sum + row.totalMinor.longValueExact() })
            assertEquals(report.selected.fuel.totalMilliliters, report.months.mapNotNull { it.slice.fuel.totalMilliliters }
                .fold(BigDecimal.ZERO, BigDecimal::add))
        }
        val year = model.annual(2026)
        val sameYear = model.snapshot(model.range(StatisticsFilter.YEAR))
        assertEquals(sameYear.selected.range, year.range)
        assertEquals(sameYear.months, year.months)
        assertEquals(sameYear.selected.expenses, year.totals)
        assertTrue(year.months.last().partial)
        assertFalse(model.annual(2025).months.last().partial)
        val clipped = model.snapshot(model.range(StatisticsFilter.CUSTOM, custom))
        assertTrue(clipped.months.all { it.partial })
        assertEquals(1, clipped.consumption.crossingCycles)
        assertNull(clipped.consumption.litersPer100Km)
        val full = model.snapshot(model.range(StatisticsFilter.ALL))
        assertDecimal("8", full.consumption.litersPer100Km)
        assertEquals(1, full.consumption.cycles)
        assertEquals(2, full.consumption.countedPurchases)
        assertEquals(5, full.consumption.purchases)
        assertEquals(2, full.consumption.unclosedPurchases)
        assertDecimal("500000", full.consumption.distanceMeters)
        assertTrue(full.consumption.coveredMillis in 1 until full.consumption.periodMillis)
    }

    @Test fun unconfirmedOrInconsistentFullMarksBreakTheChainAndZeroDistanceIsUnavailable() {
        val a = fuel(1, "2026-04-01", 25, 0, full = true, meters = 100_000)
        val b = fuel(2, "2026-04-03", 10, 0, full = true, meters = 200_000)
        val c = fuel(3, "2026-04-07", 20, 0, full = true, meters = 400_000)
        val range = AnalyticsRange(date("2026-04-01"), today)
        fun measure(entries: List<FuelEntry>, readings: List<OdometerReading>) =
            FuelConsumption.measure(entries, readings, zone, range)
        assertEquals(2, measure(listOf(a, b, c), listOf(anchor(a), anchor(c))).rejectedCycles)
        assertNull(measure(listOf(a, b, c), listOf(anchor(a), anchor(c))).litersPer100Km)
        val zero = c.copy(odometerMeters = a.odometerMeters)
        assertNull(measure(listOf(a, zero), listOf(anchor(a), anchor(zero))).litersPer100Km)
        val contradictory = b.copy(fullTank = false, odometerMeters = 500_000)
        assertNull(measure(listOf(a, contradictory, c), listOf(anchor(a), anchor(c))).litersPer100Km)
        val mixed = b.copy(fullTank = false, fuelType = "Дизель")
        assertNull(measure(listOf(a, mixed, c), listOf(anchor(a), anchor(c))).litersPer100Km)
        val duplicate = b.copy(measuredAtUtc = a.measuredAtUtc, fullTank = false)
        assertNull(measure(listOf(a, duplicate, c), listOf(anchor(a), anchor(c))).litersPer100Km)
    }

    @Test fun savingsKeepFullPrecisionUntilDisplayedAndProcessARealMileageBaseline() {
        val model = model(readings = listOf(
            OdometerReading(1, measuredAtUtc = time("2025-07-01"), meters = 100_000_000),
            OdometerReading(2, measuredAtUtc = time("2026-04-01"), meters = 110_500_000)
        ))
        val baseline = model.snapshot(model.range(StatisticsFilter.CURRENT)).goalMileageBaseline
        assertEquals(9, baseline.averageMonthCount)
        val goal = MonthlyGoal(monthEpochDay = today.withDayOfMonth(1).toEpochDay(), currency = "UAH",
            mileageLimitMeters = 500_000, consumptionMillilitersPer100Km = 8_000, priceMillisPerLiter = 79_000)
        assertEquals(BigDecimal("4213.33"),
            projectedFuelSavings(baseline.averageMonthlyMeters, goal)!!.setScale(2, RoundingMode.HALF_UP))
        assertDecimal("0", projectedFuelSavings(baseline.averageMonthlyMeters, goal.copy(mileageLimitMeters = 1_200_000)))
        assertNull(projectedFuelSavings(null, goal))
        assertNull(projectedFuelSavings(baseline.averageMonthlyMeters, goal.copy(priceMillisPerLiter = null)))
    }

    @Test fun forecastUsesOnlyCompletedDaysAndPreservesMissingAndZeroAmounts() {
        val paid = fuel(1, "2026-04-05", liters = 10, paid = 1_000_00)
        val zero = fuel(2, "2026-04-07", liters = 5, paid = 0, currency = "EUR")
        val currentDay = fuel(3, "2026-04-11", liters = 7, paid = 900_00)
        fun forecast(model: VehicleAnalytics) = model.snapshot(model.range(StatisticsFilter.CURRENT)).spendingForecast
        val valid = forecast(model(fuel = listOf(paid, zero, currentDay)))
        assertEquals(10, valid.completedDays)
        assertEquals(AnalyticsRange(date("2026-04-01"), date("2026-04-10")), valid.observed)
        assertDecimal("300000", valid.totalsMinor["UAH"])
        assertDecimal("0", valid.totalsMinor["EUR"])
        assertTrue(forecast(model(day = date("2026-04-07"), fuel = listOf(paid))).totalsMinor.isEmpty())
        assertTrue(forecast(model()).totalsMinor.isEmpty())
        assertTrue(forecast(model(fuel = listOf(currentDay))).totalsMinor.isEmpty())
        assertNull(forecast(model(day = date("2026-04-01"))).observed)
    }

    @Test fun averagesCountOnlyFullRecordedMonthsAndCompareEqualCompletedDaysAcrossFebruary() {
        val first = fuel(1, "2026-01-17", 20, 4_000_00)
        val february = fuel(2, "2026-02-07", 10, 1_000_00)
        val march = fuel(3, "2026-03-10", 10, 2_000_00)
        val gapModel = model(day = date("2026-05-01"), fuel = listOf(first, february, march))
        val average = gapModel.snapshot(gapModel.range(StatisticsFilter.ALL)).expensesAverage.single()
        assertEquals(3, average.months)
        assertEquals(YearMonth.of(2026, 2), average.firstMonth)
        assertEquals(YearMonth.of(2026, 4), average.lastMonth)
        assertDecimal("100000", average.totalMinor)
        val shortMonth = model(day = date("2026-03-31"), fuel = listOf(first, february, march,
            fuel(4, "2026-03-29", liters = 10, paid = 1_000_00)))
        val result = shortMonth.snapshot(shortMonth.range(StatisticsFilter.CURRENT))
        val comparison = requireNotNull(result.comparison)
        assertEquals(date("2026-02-28"), comparison.previous.range.last)
        assertEquals(date("2026-03-28"), comparison.current.range.last)
        assertEquals(mapOf("UAH" to 2_000_00L), totals(comparison.current.expenses))
        assertTrue(result.months.single().partial)
    }

    @Test fun knownZeroMileageAndMissingHistoryRemainDistinctAndCostPerKmRequiresCoverage() {
        val purchase = fuel(1, "2026-04-04", 20, 12_00)
        val first = OdometerReading(1, measuredAtUtc = time("2026-04-01"), meters = 100_000)
        val last = first.copy(id = 2, measuredAtUtc = time("2026-04-12"))
        fun current(model: VehicleAnalytics) = model.snapshot(model.range(StatisticsFilter.CURRENT))
        val known = current(model(readings = listOf(first, last), fuel = listOf(purchase)))
        assertDecimal("0", known.selected.mileage.meters)
        assertTrue(known.selected.mileage.fullyCovered)
        assertNull(known.selected.expenses.single().perKilometer)
        val partial = current(model(readings = listOf(first, last.copy(measuredAtUtc = time("2026-04-10"),
            meters = 200_000)), fuel = listOf(purchase)))
        assertFalse(partial.selected.mileage.fullyCovered)
        assertNull(partial.selected.expenses.single().perKilometer)
        val covered = current(model(readings = listOf(first, last.copy(meters = 200_000)), fuel = listOf(purchase)))
        assertDecimal("0.12", covered.selected.expenses.single().perKilometer)
        val none = current(model())
        assertNull(none.selected.mileage.meters)
        assertNull(none.selected.fuel.totalMilliliters)
        assertNull(none.consumption.litersPer100Km)
        assertTrue(none.selected.expenses.isEmpty())
        assertEquals(AnalyticsRange(today, today), model().range(StatisticsFilter.ALL))
    }

    private data class Expected(val first: String, val last: String, val liters: Int, val uah: Long, val eur: Long)

    private fun date(iso: String) = LocalDate.parse(iso)
    private fun time(iso: String) = date(iso).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun model(day: LocalDate = today, readings: List<OdometerReading> = emptyList(),
                      fuel: List<FuelEntry> = emptyList(), maintenance: List<MaintenanceEntry> = emptyList()) =
        VehicleAnalytics(zone, day, readings, fuel, maintenance, emptyList())

    private fun fuel(id: Long, day: String, liters: Long, paid: Long, full: Boolean = false,
                     meters: Long? = null, currency: String = "UAH") =
        FuelEntry(id = id, measuredAtUtc = time(day), station = "Fixture", fuelType = "Бензин",
            milliliters = liters * 1_000, nominalPriceMillis = 79_000, paidMinor = paid,
            currency = currency, odometerMeters = meters, odometerReadingId = id.takeIf { meters != null }, fullTank = full)

    private fun anchor(fuel: FuelEntry) = OdometerReading(id = fuel.id, measuredAtUtc = fuel.measuredAtUtc,
        meters = requireNotNull(fuel.odometerMeters))

    private fun service(iso: String, code: String, amount: Long) =
        MaintenanceEntry(performedEpochDay = date(iso).toEpochDay(), odometerMeters = 0,
            category = MaintenanceCategory.OIL_FILTERS, title = "Fixture", laborMinor = amount, currency = code, totalMinor = amount)

    private fun totals(rows: List<ExpenseCurrency>) = rows.associate { it.currency to it.totalMinor.longValueExact() }
    private fun assertDecimal(expected: String, actual: BigDecimal?) =
        assertEquals(BigDecimal(expected).stripTrailingZeros(), actual?.stripTrailingZeros())
}
