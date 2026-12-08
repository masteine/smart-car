package ua.playauto

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class FuelTest {
    private val utc = ZoneId.of("UTC")
    private fun day(value: String) = LocalDate.parse(value)
    private fun entry(time: String, ml: Long, paid: Long, currency: String = "UAH", discount: Long = 0) = FuelEntry(
        measuredAtUtc = Instant.parse(time).toEpochMilli(), station = "Test", fuelType = "A95",
        milliliters = ml, nominalPriceMillis = 80_000, paidMinor = paid, discountMinor = discount,
        currency = currency, odometerMeters = null, odometerReadingId = null, fullTank = false, comment = ""
    )
    private fun exact(expected: String, value: BigDecimal?) {
        assertNotNull(value)
        assertEquals(0, BigDecimal(expected).compareTo(value!!))
    }

    @Test fun weightedActualPriceDoesNotDeductDiscountTwiceOrMixCurrencies() {
        val entries = listOf(
            entry("2025-01-02T00:00:00Z", 20_500, 160_000, discount = 4_000),
            entry("2025-01-30T23:59:59Z", 29_500, 230_000),
            entry("2025-01-30T23:59:59Z", 10_000, 1_850, "EUR")
        )
        val report = Fuel.summary(entries, utc, day("2025-01-01"), day("2025-01-31"))
        exact("60000", report.totalMilliliters)
        assertEquals(listOf("EUR", "UAH"), report.currencies.map { it.currency })
        val eur = report.currencies.first()
        exact("10000", eur.milliliters)
        exact("18.50", Fuel.major(eur.paidMinor, eur.currency))
        exact("1.85", eur.effectivePrice)
        val uah = report.currencies.last()
        exact("50000", uah.milliliters)
        exact("3900", Fuel.major(uah.paidMinor, uah.currency))
        exact("78", uah.effectivePrice)
    }

    @Test fun monthlyBucketsUseTheSameClippedDateFilterAndZone() {
        val zone = ZoneId.of("Europe/Kyiv")
        val entries = listOf(
            entry("2025-01-30T21:59:59.999Z", 1, 1), // before selected days
            entry("2025-01-30T22:00:00Z", 1500, 123), // Jan 31 start in Kyiv
            entry("2025-01-31T22:00:00Z", 2500, 456), // Feb 1 start in Kyiv
            entry("2025-02-01T22:00:00Z", 1, 1) // Feb 2 start, excluded
        )
        val readings = listOf(
            OdometerReading(measuredAtUtc = day("2025-01-31").atStartOfDay(zone).toInstant().toEpochMilli(), meters = 100_000),
            OdometerReading(measuredAtUtc = day("2025-02-02").atStartOfDay(zone).toInstant().toEpochMilli(), meters = 140_000)
        )
        val first = day("2025-01-31")
        val last = day("2025-02-01")
        val months = Fuel.months(readings, entries, zone, first, last)
        assertEquals(listOf("2025-01", "2025-02"), months.map { it.month.toString() })
        assertTrue(months.all { it.mileage.fullyCovered })
        exact("20000", months[0].mileage.meters)
        exact("20000", months[1].mileage.meters)
        exact("1500", months[0].fuel.totalMilliliters)
        exact("2500", months[1].fuel.totalMilliliters)
        exact("4000", Fuel.summary(entries, zone, first, last).totalMilliliters)
        exact("579", months.map { it.fuel.currencies.single().paidMinor }.reduce(BigDecimal::add))
        exact("579", Fuel.summary(entries, zone, first, last).currencies.single().paidMinor)
    }

    @Test fun missingPurchasesAndFreeFuelAreDistinct() {
        val start = day("2025-01-01")
        val end = day("2025-02-28")
        val months = Fuel.months(emptyList(), listOf(entry("2025-02-01T00:00:00Z", 1000, 0)), utc, start, end)
        assertNull(months[0].fuel.totalMilliliters)
        assertTrue(months[0].fuel.currencies.isEmpty())
        exact("0", months[1].fuel.currencies.single().paidMinor)
        exact("0", months[1].fuel.currencies.single().effectivePrice)
        assertTrue(months.all { it.mileage.meters == null })
    }

    @Test fun currencyScalesAndOverflowAreHandledWithoutFloatingPoint() {
        assertEquals(2, Fuel.currencyScale("UAH"))
        assertEquals(0, Fuel.currencyScale("JPY"))
        assertEquals(3, Fuel.currencyScale("KWD"))
        assertEquals(20500L, Fuel.parseFixed("20,5", 3))
        assertEquals(160000L, Fuel.parseFixed("1600.00", 2))
        for (invalid in listOf("-1", "1.234", "1e3", "99999999999999999999", "1,2.3", "")) {
            assertTrue("Must reject $invalid", runCatching { Fuel.parseFixed(invalid, 2) }.isFailure)
        }
        assertTrue(runCatching { Fuel.currencyScale("XYZ") }.isFailure)
        assertTrue(runCatching { Fuel.currencyScale("XXX") }.isFailure)
        val rows = List(2) { entry("2025-01-01T00:00:00Z", Long.MAX_VALUE, Long.MAX_VALUE, "JPY") }
        val total = Fuel.summary(rows, utc, day("2025-01-01"), day("2025-01-01")).currencies.single()
        exact("18446744073709551614", total.paidMinor)
        exact("18446744073709551614", total.milliliters)
        exact("1000", total.effectivePrice)
    }
}
