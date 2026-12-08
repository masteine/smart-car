package ua.playauto

import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal data class MileagePeriod(
    val meters: BigDecimal?,
    val coveredMillis: Long,
    val periodMillis: Long,
    val estimated: Boolean,
    val sources: Set<MileageSource>,
    val interpolated: Boolean = estimated
) {
    val fullyCovered: Boolean get() = meters != null && coveredMillis == periodMillis
}

internal data class MileageReport(
    val latest: OdometerReading?,
    val currentMonth: MileagePeriod,
    val currentYear: MileagePeriod,
    val previousMonth: MileagePeriod,
    val averageMonthlyMeters: BigDecimal?,
    val averageMonthCount: Int,
    val averageEstimated: Boolean
)

internal object Mileage {
    fun period(readings: List<OdometerReading>, zone: ZoneId, firstDay: LocalDate, lastDay: LocalDate): MileagePeriod =
        Timeline(readings).period(zone, firstDay, lastDay)

    fun report(readings: List<OdometerReading>, zone: ZoneId, today: LocalDate): MileageReport =
        Timeline(readings).report(zone, today)

    /** Reuse the same nonoverlapping intervals for cards, monthly charts and arbitrary ranges. */
    class Timeline(readings: List<OdometerReading>, trips: List<TripMetrics> = emptyList()) {
        private val anchors = actualAnchors(readings)
        private val intervals = reconcile(anchors, trips)

        fun period(zone: ZoneId, firstDay: LocalDate, lastDay: LocalDate): MileagePeriod {
            require(firstDay <= lastDay) { "Invalid date interval" }
            val start = firstDay.startUtc(zone)
            val end = lastDay.plusDays(1).startUtc(zone)
            var meters = BigDecimal.ZERO
            var covered = 0L
            var interpolated = false
            val sources = mutableSetOf<MileageSource>()

            val position = intervals.binarySearchBy(start) { it.from }
            val firstInterval = if (position >= 0) position else (-position - 2).coerceAtLeast(0)
            for (index in firstInterval until intervals.size) {
                val segment = intervals[index]
                if (segment.from >= end) break
                val from = maxOf(start, segment.from)
                val to = minOf(end, segment.to)
                if (from >= to) continue
                meters += segment.metersBetween(from, to)
                covered += to - from
                interpolated = interpolated || segment is Actual && (from != segment.from || to != segment.to)
                sources += segment.sources
            }
            return MileagePeriod(meters.takeIf { covered > 0 }, covered, end - start,
                interpolated || MileageSource.SPEED in sources, sources.toSet(), interpolated)
        }

        fun report(zone: ZoneId, today: LocalDate): MileageReport {
            val month = YearMonth.from(today)
            val previous = month.minusMonths(1)
            var averageMeters = BigDecimal.ZERO
            var averageCount = 0
            var averageEstimated = false

            if (intervals.isNotEmpty()) {
                val start = intervals.first().from
                val firstMonth = YearMonth.from(Instant.ofEpochMilli(start).atZone(zone))
                var fullMonth = if (start == firstMonth.atDay(1).startUtc(zone)) firstMonth else firstMonth.plusMonths(1)
                val endExclusive = minOf(month,
                    YearMonth.from(Instant.ofEpochMilli(intervals.last().to).atZone(zone)))
                while (fullMonth < endExclusive) {
                    val candidate = period(zone, fullMonth.atDay(1), fullMonth.atEndOfMonth())
                    if (candidate.fullyCovered) {
                        averageMeters += checkNotNull(candidate.meters)
                        averageCount++
                        averageEstimated = averageEstimated || candidate.estimated
                    }
                    fullMonth = fullMonth.plusMonths(1)
                }
            }

            return MileageReport(
                latest = anchors.lastOrNull(),
                currentMonth = period(zone, month.atDay(1), today),
                currentYear = period(zone, today.withDayOfYear(1), today),
                previousMonth = period(zone, previous.atDay(1), previous.atEndOfMonth()),
                averageMonthlyMeters = averageMeters.takeIf { averageCount > 0 }
                    ?.divide(BigDecimal.valueOf(averageCount.toLong()), MathContext.DECIMAL128),
                averageMonthCount = averageCount,
                averageEstimated = averageEstimated
            )
        }
    }

    private sealed interface Segment {
        val from: Long
        val to: Long
        val sources: Set<MileageSource>

        fun metersBetween(from: Long, to: Long): BigDecimal
    }

    private class Actual(left: OdometerReading, right: OdometerReading) : Segment {
        override val from = left.measuredAtUtc
        override val to = right.measuredAtUtc
        override val sources = setOf(left.source, right.source)
        private val meters = BigDecimal.valueOf(right.meters - left.meters)
        private val duration = BigDecimal.valueOf(to - from)

        override fun metersBetween(from: Long, to: Long) = distanceAt(to) - distanceAt(from)

        private fun distanceAt(utc: Long): BigDecimal = when (utc) {
            from -> BigDecimal.ZERO
            to -> meters
            else -> meters.multiply(BigDecimal.valueOf(utc - from)).divide(duration, MathContext.DECIMAL128)
        }
    }

    private class Estimated(override val from: Long, override val to: Long, private val speed: SpeedSegment) : Segment {
        override val sources get() = setOf(MileageSource.SPEED)
        override fun metersBetween(from: Long, to: Long) = speed.metersBetween(from, to)
    }

    private fun reconcile(anchors: List<OdometerReading>, trips: List<TripMetrics>): List<Segment> {
        val actual = anchors.zipWithNext(::Actual)
        val estimates = trips.sortedBy { it.id }.flatMap { it.speedSegments }.sortedBy { it.startedAtUtc }
        val segments = actual.toMutableList<Segment>()
        var coveredUntil = Long.MIN_VALUE

        // Clock changes can make two sequential trips overlap on the UTC timeline.
        // The earliest segment start wins; equal start times prefer the older trip ID.
        for (speed in estimates) {
            fun addEstimate(from: Long, to: Long) {
                val start = maxOf(from, coveredUntil)
                if (start < to) {
                    segments += Estimated(start, to, speed)
                    coveredUntil = to
                }
            }

            if (actual.isEmpty()) {
                addEstimate(speed.startedAtUtc, speed.endedAtUtc)
            } else {
                addEstimate(speed.startedAtUtc, minOf(speed.endedAtUtc, actual.first().from))
                addEstimate(maxOf(speed.startedAtUtc, actual.last().to), speed.endedAtUtc)
            }
        }
        return segments.sortedBy { it.from }
    }

    private fun actualAnchors(readings: List<OdometerReading>): List<OdometerReading> {
        val sorted = readings.filter { it.source == MileageSource.MANUAL || it.source == MileageSource.OBD }
            .sortedWith(compareBy({ it.measuredAtUtc }, { it.id }))
        require(sorted.zipWithNext().all { (a, b) ->
            a.vehicleId == b.vehicleId && b.meters >= a.meters && (a.measuredAtUtc != b.measuredAtUtc || a.meters == b.meters)
        }) { "Incompatible odometer anchors" }
        return sorted.distinctBy { it.measuredAtUtc }
    }

    private fun LocalDate.startUtc(zone: ZoneId): Long = atStartOfDay(zone).toInstant().toEpochMilli()
}
