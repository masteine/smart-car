package ua.playauto

import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpensesTest {
    private val zone = ZoneId.of("Europe/Kyiv")
    private val first = LocalDate.of(2026, 10, 1)
    private val last = first.plusDays(2)
    private fun at(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
    private fun fuel(day: LocalDate, total: Long, code: String) = FuelEntry(measuredAtUtc = at(day), station = "OKKO",
        fuelType = "А-95", milliliters = 1000, nominalPriceMillis = 1000, paidMinor = total, currency = code)
    private fun service(day: LocalDate, total: Long, category: MaintenanceCategory, code: String = "UAH") =
        MaintenanceEntry(performedEpochDay = day.toEpochDay(), odometerMeters = 1000, category = category, title = "Service",
            laborMinor = 0, currency = code, totalMinor = total)
    private fun coverage(distance: Long, full: Boolean = true) = MileagePeriod(BigDecimal.valueOf(distance),
        if (full) 1000 else 750, 1000, false, setOf(MileageSource.MANUAL))
    private fun summary(fuel: List<FuelEntry>, service: List<MaintenanceEntry>, mileage: MileagePeriod = coverage(500_000)) =
        Expenses.summary(Fuel.summary(fuel, zone, first, last), service, first, last, mileage)

    @Test fun breakdownAddsEachRecordOnceAndRespectsCurrencyAndCalendar() {
        val records = summary(listOf(fuel(first, 100_001, "UAH"), fuel(last, 500, "EUR"), fuel(last.plusDays(1), 1, "UAH")),
            listOf(service(first, 30_003, MaintenanceCategory.ENGINE), service(last, 20_004, MaintenanceCategory.BRAKES),
                service(last, 2, MaintenanceCategory.ENGINE), service(first.minusDays(1), 9, MaintenanceCategory.ENGINE),
                service(first, 7, MaintenanceCategory.AC, "EUR")))
        assertEquals(listOf("EUR", "UAH"), records.map { it.currency })
        val uah = records.last()
        assertEquals(BigDecimal("50009"), uah.maintenanceMinor)
        assertEquals(BigDecimal("30005"), uah.categoriesMinor.getValue(MaintenanceCategory.ENGINE))
        assertEquals(BigDecimal("20004"), uah.categoriesMinor.getValue(MaintenanceCategory.BRAKES))
        assertEquals(BigDecimal("150010"), uah.totalMinor)
        assertEquals(0, BigDecimal("3.0002").compareTo(uah.perKilometer))
        assertEquals(BigDecimal("507"), records.first().totalMinor)
    }

    @Test fun noDistanceOrPartialDistanceDoesNotProducePrice() {
        val records = listOf(service(first, 0, MaintenanceCategory.OTHER))
        val absent = MileagePeriod(null, 0, 1000, false, emptySet())
        for (period in listOf(absent, coverage(500_000, false), coverage(0))) {
            val item = summary(emptyList(), records, period).single()
            assertNull(item.perKilometer)
            assertNull(item.fuelMinor)
            assertEquals(BigDecimal.ZERO, item.totalMinor)
        }
        assertTrue(summary(emptyList(), emptyList()).isEmpty())
        assertEquals(0, BigDecimal.ZERO.compareTo(summary(emptyList(), records).single().perKilometer))
    }

    @Test fun aggregateBeyondLongIsExact() {
        val entries = listOf(service(first, Long.MAX_VALUE, MaintenanceCategory.OTHER),
            service(last, Long.MAX_VALUE, MaintenanceCategory.OTHER))
        assertEquals(BigDecimal("18446744073709551614"), summary(emptyList(), entries).single().totalMinor)
    }

    @Test fun maintenanceTotalRejectsNegativeAndOverflowingMinorUnits() {
        assertEquals(211_014L, maintenanceTotal(12_999, listOf(170_005, 28_010)))
        assertTrue(runCatching { maintenanceTotal(0, listOf(-1)) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { maintenanceTotal(Long.MAX_VALUE, listOf(1)) }.exceptionOrNull() is IllegalArgumentException)
    }
}
