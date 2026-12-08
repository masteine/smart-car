package ua.playauto

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class TripAnalyticsTest {
    private fun sample(ms: Long, pid: Pid, value: Double) = Sample(1, 0, ms, pid.name, value, pid.unit)

    private fun metrics(samples: List<Sample>, events: List<TripEvent> = emptyList(), start: Long = 0,
                        id: Long = 1, interrupted: Boolean = false): TripMetrics {
        val ordered = samples.sortedBy { it.offsetMs }.mapIndexed { index, row -> row.copy(sequence = index.toLong()) }
        val duration = ordered.last().offsetMs
        return TripAnalytics.calculate(Trip(id = id, startedAtUtc = start, startSource = "manual",
            endedAtUtc = start + duration, durationMs = duration,
            status = if (interrupted) "interrupted" else "completed", openSlot = null), ordered, events)
    }

    @Test fun gapAndPidStalenessEachExcludeDistance() {
        val speeds = listOf(0L, 1_000L, 9_000L, 10_000L).map { sample(it, Pid.SPEED, 36.0) }
        val gap = listOf(TripEvent(1, 1_000, "gap", "link"), TripEvent(1, 9_000, "resume", "restored"))
        val otherPids = (1L..10L).flatMap {
            listOf(sample(it * 1_000, Pid.RPM, 900.0), sample(it * 1_000, Pid.TEMP, 70.0))
        }
        for (record in listOf(metrics(speeds, gap), metrics(speeds + otherPids))) {
            assertEquals(20.0, record.distanceMeters!!.toDouble(), 0.0)
            assertEquals(36.0, record.averageKmh!!.toDouble(), 0.0)
            assertEquals(36.0, record.maxKmh!!, 0.0)
            assertEquals(TripCoverage(2_000, 10_000), record.speedCoverage)
            assertEquals(CoverageStatus.PARTIAL, record.speedCoverage.status)
            assertNull(record.shortTrip)
        }
    }

    @Test fun evenAFastReconnectBreaksThePairAndRejectsLateInitialTemp() {
        val speeds = listOf(0L, 1_000L, 2_000L, 3_000L).map { sample(it, Pid.SPEED, 36.0) }
        val coolant = sample(2_000, Pid.TEMP, 39.0)
        val events = listOf(TripEvent(1, 1_000, "gap", "link"), TripEvent(1, 2_000, "resume", "restored"))
        val record = metrics(speeds + coolant, events)
        assertEquals(20.0, record.distanceMeters!!.toDouble(), 0.0)
        assertNull(record.initialCoolantC)
        assertNull(record.coldStart)
    }

    @Test fun rpmAndSpeedCoverageUseOnlyTheirSharedConfirmedIntervalsForIdle() {
        val values = listOf(sample(0, Pid.RPM, 800.0), sample(800, Pid.SPEED, 0.0),
            sample(1_200, Pid.RPM, 900.0), sample(1_600, Pid.SPEED, 0.0),
            sample(2_500, Pid.SPEED, 36.0), sample(2_500, Pid.RPM, 1_000.0),
            sample(3_000, Pid.RPM, 0.0), sample(4_000, Pid.RPM, 0.0))
        val record = metrics(values)
        assertEquals(2_500L, record.engineMs)
        assertEquals(TripCoverage(3_500, 4_000), record.engineCoverage)
        assertEquals(800L, record.idleMs)
        assertEquals(TripCoverage(1_700, 4_000), record.idleCoverage)
        assertNull(record.initialCoolantC)
        assertNull(record.coldStart)

        val stopped = metrics(listOf(sample(0, Pid.SPEED, 0.0), sample(0, Pid.RPM, 0.0),
            sample(1_000, Pid.RPM, 0.0), sample(1_000, Pid.SPEED, 0.0)))
        assertEquals(0L, stopped.engineMs)
        assertEquals(0L, stopped.idleMs)
        assertEquals(0, stopped.distanceMeters!!.signum())
        assertEquals(false, stopped.shortTrip)
    }

    @Test fun freshnessColdAndShortThresholdsAreExplicit() {
        val values = listOf(sample(0, Pid.SPEED, 36.0), sample(0, Pid.RPM, 800.0),
            sample(1_000, Pid.RPM, 800.0), sample(3_000, Pid.SPEED, 36.0))
        assertEquals(true, metrics(values).shortTrip)
        assertEquals(null, metrics(values, interrupted = true).shortTrip)
        assertEquals(true, metrics(values + sample(10_000, Pid.TEMP, 49.0)).coldStart)
        assertEquals(false, metrics(values + sample(10_000, Pid.TEMP, 50.0)).coldStart)
        assertNull(metrics(values + sample(10_001, Pid.TEMP, 49.0)).initialCoolantC)
        assertNull(metrics(listOf(sample(0, Pid.TEMP, 49.0), sample(1_000, Pid.RPM, 800.0))).coldStart)

        val last = values.last()
        val stale = metrics(values.dropLast(1) + last.copy(offsetMs = 3_001))
        assertNull(stale.distanceMeters)
        assertEquals(36.0, stale.maxKmh!!, 0.0)
        assertEquals(CoverageStatus.NONE, stale.speedCoverage.status)

        val exact = (0L..166L).map { sample(it * 3_000, Pid.SPEED, 36.0) } + sample(500_000, Pid.SPEED, 36.0)
        val long = metrics(exact)
        assertEquals(0, BigDecimal.valueOf(5_000).compareTo(long.distanceMeters))
        assertEquals(false, long.shortTrip)
        assertEquals(true, metrics(exact.dropLast(1)).shortTrip)
    }

    @Test fun invalidSpeedAndOrphanResumeDoNotBridgeTwoGoodSamples() {
        val ordered = listOf(sample(0, Pid.SPEED, 36.0), sample(1_000, Pid.SPEED, Double.NaN),
            sample(2_000, Pid.SPEED, 36.0))
        assertNull(metrics(ordered).distanceMeters)
        assertNull(metrics(ordered.filter { it.value.isFinite() },
            listOf(TripEvent(1, 1_000, "resume", "restored"))).distanceMeters)
    }

    @Test fun summariesUseLocalStartAndReportKnownAndUnknownSeparately() {
        val zone = ZoneId.of("Europe/Kyiv")
        val from = LocalDate.of(2026, 2, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        val known = listOf(sample(0, Pid.SPEED, 36.0), sample(0, Pid.TEMP, 40.0),
            sample(0, Pid.RPM, 900.0), sample(1_000, Pid.RPM, 900.0), sample(1_000, Pid.SPEED, 36.0))
        val first = metrics(known, start = from - 500)
        val second = metrics(known, start = from, id = 2)
        val third = metrics(listOf(sample(0, Pid.SPEED, 36.0), sample(4_000, Pid.SPEED, 36.0)),
            start = from + 3_600_000, id = 3, interrupted = true)
        val day = LocalDate.of(2026, 2, 1)
        val result = TripAnalytics.period(listOf(first, second, third), zone, day, day)
        assertEquals(2, result.count)
        assertEquals(0, BigDecimal.TEN.compareTo(result.averageDistanceMeters))
        assertEquals(1, result.tripsWithDistance)
        assertEquals(1, result.shortTrips)
        assertEquals(1, result.tripsWithShortClassification)
        assertEquals(1, result.coldStarts)
        assertEquals(1, result.tripsWithStartClassification)
        assertEquals(1_000L, result.engineMs)
        assertEquals(TripCoverage(1_000, 5_000), result.engineCoverage)
        assertEquals(TripCoverage(1_000, 5_000), result.speedCoverage)
        val empty = TripAnalytics.period(listOf(first, second, third), zone, day.plusDays(1), day.plusDays(1))
        assertEquals(0, empty.count)
        assertNull(empty.averageDistanceMeters)
        assertNull(empty.engineMs)
    }

    @Test fun actualWinsCoveredSliceAndVariableSpeedRemainderIsPreserved() {
        val utc = ZoneId.of("UTC")
        val midnight = Instant.parse("2026-02-01T00:00:00Z").toEpochMilli()
        val before = LocalDate.of(2026, 1, 31)
        val after = before.plusDays(1)
        val trip = metrics(listOf(sample(0, Pid.SPEED, 0.0), sample(2_000, Pid.SPEED, 72.0)),
            start = midnight - 1_000)
        val leftAnchor = OdometerReading(measuredAtUtc = midnight - 500, meters = 1_000)
        val rightAnchor = OdometerReading(measuredAtUtc = midnight + 500, meters = 1_100)
        val readings = listOf(leftAnchor, rightAnchor)
        val mileage = Mileage.Timeline(readings, listOf(trip))
        val jan = mileage.period(utc, before, before)
        val feb = mileage.period(utc, after, after)
        val both = mileage.period(utc, before, after)
        assertEquals(BigDecimal("51.25"), jan.meters)
        assertEquals(BigDecimal("58.75"), feb.meters)
        assertEquals(BigDecimal("110.00"), both.meters)
        assertEquals(jan.meters!! + feb.meters!!, both.meters)
        assertEquals(1_000L, jan.coveredMillis)
        assertEquals(2_000L, both.coveredMillis)
        assertEquals(setOf(MileageSource.MANUAL, MileageSource.SPEED), both.sources)
        assertTrue(jan.interpolated)
        assertFalse(both.interpolated)
        assertEquals(rightAnchor, mileage.report(utc, after).latest)
        val chart = Fuel.months(mileage, emptyList(), utc, before, after)
        assertEquals(listOf(jan, feb), chart.map { it.mileage })

        val afterDeletion = Mileage.Timeline(listOf(leftAnchor), listOf(trip)).period(utc, before, after)
        assertEquals(20.0, afterDeletion.meters!!.toDouble(), 0.0)
        assertEquals(setOf(MileageSource.SPEED), afterDeletion.sources)
        assertEquals(2_000L, afterDeletion.coveredMillis)
    }

    @Test fun utcOverlapsGetOnlyOneEstimateAndKnownZeroSurvives() {
        val zone = ZoneId.of("UTC")
        val date = LocalDate.of(2026, 12, 1)
        val from = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val first = metrics(listOf(sample(0, Pid.SPEED, 0.0), sample(2_000, Pid.SPEED, 0.0)), start = from)
        val overlap = metrics(listOf(sample(0, Pid.SPEED, 36.0), sample(2_000, Pid.SPEED, 36.0)),
            start = from + 1_000, id = 2)
        val tied = overlap.copy(id = 3, speedSegments = first.speedSegments.map { it.copy(startKmh = 72.0, endKmh = 72.0) })
        val combined = Mileage.Timeline(emptyList(), listOf(overlap, tied, first)).period(zone, date, date)
        assertEquals(10.0, combined.meters!!.toDouble(), 0.0)
        assertEquals(3_000L, combined.coveredMillis)
        val zero = Mileage.Timeline(emptyList(), listOf(first)).period(zone, date, date)
        assertEquals(0, zero.meters!!.signum())
        assertTrue(zero.estimated)
        assertNull(Mileage.Timeline(emptyList()).period(zone, date, date).meters)
    }
}
