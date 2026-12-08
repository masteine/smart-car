package ua.playauto

import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class MileageTest {
    private val kyiv = ZoneId.of("Europe/Kyiv")
    private val utc = ZoneId.of("UTC")

    private fun date(value: String) = LocalDate.parse(value)

    private fun reading(day: String, meters: Long, zone: ZoneId = kyiv, source: MileageSource = MileageSource.MANUAL) =
        OdometerReading(id = 0, vehicleId = 1, measuredAtUtc = date(day).atStartOfDay(zone).toInstant().toEpochMilli(),
            meters = meters, source = source)

    private fun period(readings: List<OdometerReading>, first: String, last: String, zone: ZoneId = kyiv) =
        Mileage.period(readings, zone, date(first), date(last))

    private fun assertMeters(expected: Long, value: BigDecimal?) {
        assertNotNull(value)
        assertEquals(0, BigDecimal.valueOf(expected).compareTo(value!!))
    }

    @Test fun januaryAndFebruaryShareDistanceWithoutExtrapolation() {
        val points = listOf(reading("2026-01-31", 100_000_000), reading("2026-02-02", 100_040_000))
        val january = period(points, "2026-01-01", "2026-01-31")
        val february = period(points, "2026-02-01", "2026-02-28")
        assertMeters(20_000, january.meters)
        assertMeters(20_000, february.meters)
        assertEquals(86_400_000L, january.coveredMillis)
        assertEquals(86_400_000L, february.coveredMillis)
        assertTrue(january.estimated)
        assertTrue(february.estimated)
        assertFalse(january.fullyCovered)
        assertFalse(february.fullyCovered)
        val complete = period(points, "2026-01-31", "2026-02-01")
        assertMeters(40_000, complete.meters)
        assertTrue(complete.fullyCovered)
        assertFalse(complete.estimated)
    }

    @Test fun yearBoundaryUsesLocalDateAndCurrentReportUsesStoredZone() {
        val points = listOf(reading("2025-12-31", 100_000), reading("2026-01-02", 140_000))
        assertMeters(20_000, period(points, "2025-01-01", "2025-12-31").meters)
        val before = Mileage.report(points, kyiv, date("2026-01-03"))
        assertMeters(20_000, before.currentMonth.meters)
        assertMeters(20_000, before.currentYear.meters)
        assertMeters(20_000, before.previousMonth.meters)
        assertEquals(0, before.averageMonthCount)
        assertNull(before.averageMonthlyMeters)

        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals(before, Mileage.report(points, kyiv, date("2026-01-03")))
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test fun springAndAutumnDstDaysUseElapsedUtcTime() {
        val newYork = ZoneId.of("America/New_York")
        val spring = listOf(reading("2025-03-08", 0, newYork), reading("2025-03-10", 47_000, newYork))
        val shortDay = period(spring, "2025-03-09", "2025-03-09", newYork)
        assertEquals(23 * 3_600_000L, shortDay.periodMillis)
        assertEquals(shortDay.periodMillis, shortDay.coveredMillis)
        assertMeters(23_000, shortDay.meters)
        assertMeters(24_000, period(spring, "2025-03-08", "2025-03-08", newYork).meters)

        val autumn = listOf(reading("2025-11-01", 0, newYork), reading("2025-11-03", 49_000, newYork))
        val longDay = period(autumn, "2025-11-02", "2025-11-02", newYork)
        assertEquals(25 * 3_600_000L, longDay.periodMillis)
        assertEquals(longDay.periodMillis, longDay.coveredMillis)
        assertMeters(25_000, longDay.meters)
    }

    @Test fun noPairAndKnownZeroAreDifferent() {
        val first = reading("2026-01-01", 1200)
        val second = reading("2026-01-02", 1200)
        val one = period(listOf(first), "2026-01-01", "2026-01-01")
        assertNull(one.meters)
        assertEquals(0L, one.coveredMillis)
        assertFalse(one.fullyCovered)
        assertNull(period(listOf(first, second), "2026-01-02", "2026-01-02").meters)
        val zero = period(listOf(first, second), "2026-01-01", "2026-01-01")
        assertMeters(0, zero.meters)
        assertTrue(zero.fullyCovered)
        assertEquals(second, Mileage.report(listOf(first, second), kyiv, date("2026-01-03")).latest)
        assertNull(Mileage.report(emptyList(), kyiv, date("2026-01-03")).latest)
    }

    @Test fun averageUsesOnlyFullyCoveredCompletedMonths() {
        val points = listOf(
            reading("2026-01-15", 100_000, utc),
            reading("2026-02-01", 110_000, utc),
            reading("2026-03-01", 140_000, utc),
            reading("2026-04-01", 150_000, utc),
            reading("2026-04-15", 160_000, utc)
        )
        val report = Mileage.report(points.reversed(), utc, date("2026-04-17"))
        assertEquals(2, report.averageMonthCount)
        assertMeters(20_000, report.averageMonthlyMeters)
        assertFalse(report.averageEstimated)
        assertMeters(10_000, report.currentMonth.meters)
        assertMeters(10_000, report.previousMonth.meters)
        assertMeters(60_000, report.currentYear.meters)
        assertFalse(report.currentMonth.fullyCovered)
        // April was completed on the calendar, but its final half is not bracketed.
        val may = Mileage.report(points, utc, date("2026-05-01"))
        assertEquals(2, may.averageMonthCount)
        assertMeters(20_000, may.averageMonthlyMeters)
    }

    @Test fun fullMonthsBoundedInsideOneIntervalMayHaveEstimatedAverage() {
        val points = listOf(reading("2026-01-31", 0, utc), reading("2026-03-02", 30_000, utc))
        val report = Mileage.report(points, utc, date("2026-03-03"))
        assertEquals(1, report.averageMonthCount)
        assertMeters(28_000, report.averageMonthlyMeters)
        assertTrue(report.averageEstimated)
    }

    @Test fun splittingRecurringFractionsPreservesSum() {
        val points = listOf(reading("2026-01-01", 0, utc), reading("2026-01-04", 1, utc))
        val fractions = (1..3).map { period(points, "2026-01-0$it", "2026-01-0$it", utc).meters!! }
        assertTrue(fractions.all { it.signum() > 0 })
        assertMeters(1, fractions.reduce(BigDecimal::add))
    }

    @Test fun estimatesAreNotActualOdometerAnchorsAndDuplicateInstantIsNotAnInterval() {
        val first = reading("2026-01-01", 1000)
        val speed = reading("2026-01-02", 8000, source = MileageSource.SPEED)
        val actual = reading("2026-01-03", 3000, source = MileageSource.OBD)
        val gps = reading("2026-01-04", 9000, source = MileageSource.GPS)
        assertNull(period(listOf(first, first.copy(id = 2)), "2026-01-01", "2026-01-01").meters)
        val report = Mileage.report(listOf(gps, speed, first, actual), kyiv, date("2026-01-04"))
        assertEquals(actual, report.latest)
        assertMeters(2000, report.currentMonth.meters)
        assertEquals(setOf(MileageSource.MANUAL, MileageSource.OBD), report.currentMonth.sources)
    }

    @Test fun nonexistentLocalDayHasNoElapsedCoverage() {
        val apia = ZoneId.of("Pacific/Apia")
        val points = listOf(reading("2011-12-29", 0, apia), reading("2011-12-31", 1000, apia))
        val missingDay = period(points, "2011-12-30", "2011-12-30", apia)
        assertEquals(0L, missingDay.periodMillis)
        assertNull(missingDay.meters)
        assertFalse(missingDay.fullyCovered)
    }
}
