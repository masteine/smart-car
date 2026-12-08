package ua.playauto

import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.time.ZoneId

private val SPEED_DIVISOR = BigDecimal.valueOf(7200)

/** A linear speed estimate anchored to the trip's monotonic sample offsets, mapped to UTC. */
internal data class SpeedSegment(
    val startedAtUtc: Long,
    val endedAtUtc: Long,
    val startKmh: Double,
    val endKmh: Double
) {
    fun metersBetween(from: Long, to: Long): BigDecimal = distanceAt(to) - distanceAt(from)

    private fun distanceAt(utc: Long): BigDecimal {
        val elapsed = BigDecimal.valueOf(utc - startedAtUtc)
        val duration = BigDecimal.valueOf(endedAtUtc - startedAtUtc)
        val left = BigDecimal.valueOf(startKmh)
        val right = BigDecimal.valueOf(endKmh)
        // The same cumulative function is used at shared boundaries, so adjacent clips add up.
        return (left.multiply(duration).multiply(BigDecimal.valueOf(2)) + (right - left).multiply(elapsed))
            .multiply(elapsed).divide(duration.multiply(SPEED_DIVISOR), MathContext.DECIMAL128)
    }
}

internal enum class CoverageStatus { NONE, PARTIAL, FULL }

internal data class TripCoverage(val coveredMs: Long, val durationMs: Long) {
    val status: CoverageStatus get() = when {
        coveredMs == 0L -> CoverageStatus.NONE
        coveredMs == durationMs -> CoverageStatus.FULL
        else -> CoverageStatus.PARTIAL
    }
}

internal data class TripMetrics(
    val id: Long,
    val startedAtUtc: Long,
    val endedAtUtc: Long,
    val startSource: String,
    val endReason: String?,
    val durationMs: Long,
    val distanceMeters: BigDecimal?,
    val averageKmh: BigDecimal?,
    val maxKmh: Double?,
    val engineMs: Long?,
    val idleMs: Long?,
    val initialCoolantC: Double?,
    val coldStart: Boolean?,
    val shortTrip: Boolean?,
    val speedCoverage: TripCoverage,
    val engineCoverage: TripCoverage,
    val idleCoverage: TripCoverage,
    val speedSegments: List<SpeedSegment>
)

internal data class TripPeriod(
    val count: Int,
    val averageDistanceMeters: BigDecimal?,
    val tripsWithDistance: Int,
    val shortTrips: Int,
    val tripsWithShortClassification: Int,
    val coldStarts: Int,
    val tripsWithStartClassification: Int,
    val engineMs: Long?,
    val speedCoverage: TripCoverage,
    val engineCoverage: TripCoverage
)

internal object TripAnalytics {
    const val PID_FRESHNESS_MS = 3_000L
    const val START_WINDOW_MS = 10_000L
    const val COLD_BELOW_C = 50.0
    private val shortBelowMeters = BigDecimal.valueOf(5_000)

    private data class Interval(val from: Long, val to: Long)
    private data class Pairing(val left: Sample, val right: Sample) {
        val from: Long get() = left.offsetMs
        val to: Long get() = right.offsetMs
        val duration: Long get() = to - from
    }

    /** Input samples are ordered by sequence. Closed trips have immutable samples and events. */
    fun calculate(trip: Trip, samples: List<Sample>, events: List<TripEvent>): TripMetrics {
        val duration = trip.durationMs
        val gaps = gaps(events, duration)
        val speeds = samples.filter { it.pid == Pid.SPEED.name && it.offsetMs in 0..duration }
        val speedPairs = pairs(speeds, Pid.SPEED, gaps)
        val segments = speedPairs.map {
            SpeedSegment(trip.startedAtUtc + it.from, trip.startedAtUtc + it.to, it.left.value, it.right.value)
        }
        val speedMs = speedPairs.sumOf { it.duration }
        val distance = if (segments.isEmpty()) null else segments.fold(BigDecimal.ZERO) { total, segment ->
            total + segment.metersBetween(segment.startedAtUtc, segment.endedAtUtc)
        }
        val maxSpeed = speeds.filter { valid(it, Pid.SPEED) }.maxOfOrNull { it.value }

        val rpm = samples.filter { it.pid == Pid.RPM.name && it.offsetMs in 0..duration }
        val enginePairs = pairs(rpm, Pid.RPM, gaps).filter { (it.left.value > 0) == (it.right.value > 0) }
        val engineCoveredMs = enginePairs.sumOf { it.duration }
        val engineMs = enginePairs.filter { it.left.value > 0 }.sumOf { it.duration }
        val (idleMs, idleCoveredMs) = idle(speedPairs, enginePairs)

        val initialEnd = minOf(START_WINDOW_MS, gaps.firstOrNull()?.from ?: duration, duration)
        val coolant = samples.firstOrNull {
            it.pid == Pid.TEMP.name && it.offsetMs in 0..initialEnd && valid(it, Pid.TEMP)
        }?.value
        val cold = coolant?.takeIf {
            enginePairs.any { pair -> pair.from < initialEnd && pair.to <= initialEnd && pair.left.value > 0 }
        }?.let { it < COLD_BELOW_C }
        val short = when {
            distance == null -> null
            distance >= shortBelowMeters -> false
            speedMs != duration -> null
            distance.signum() == 0 -> false
            trip.status == "interrupted" -> null
            else -> true
        }

        return TripMetrics(trip.id, trip.startedAtUtc, trip.endedAtUtc ?: (trip.startedAtUtc + duration),
            trip.startSource, trip.endReason, duration, distance,
            distance?.multiply(BigDecimal.valueOf(3600))?.divide(BigDecimal.valueOf(speedMs), MathContext.DECIMAL128),
            maxSpeed, engineMs.takeIf { engineCoveredMs > 0 }, idleMs.takeIf { idleCoveredMs > 0 },
            coolant, cold, short, TripCoverage(speedMs, duration), TripCoverage(engineCoveredMs, duration),
            TripCoverage(idleCoveredMs, duration), segments)
    }

    fun period(metrics: List<TripMetrics>, zone: ZoneId, firstDay: LocalDate, lastDay: LocalDate): TripPeriod {
        require(firstDay <= lastDay)
        val from = firstDay.atStartOfDay(zone).toInstant().toEpochMilli()
        val to = lastDay.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val selected = metrics.filter { it.startedAtUtc in from until to }
        val knownDistances = selected.mapNotNull { it.distanceMeters }
        val duration = selected.sumOf { it.durationMs }
        val engineCoveredMs = selected.sumOf { it.engineCoverage.coveredMs }
        return TripPeriod(selected.size, knownDistances.takeIf { it.isNotEmpty() }?.let { distances ->
            distances.fold(BigDecimal.ZERO, BigDecimal::add).divide(BigDecimal.valueOf(distances.size.toLong()), MathContext.DECIMAL128)
        }, knownDistances.size, selected.count { it.shortTrip == true }, selected.count { it.shortTrip != null },
            selected.count { it.coldStart == true }, selected.count { it.coldStart != null },
            selected.sumOf { it.engineMs ?: 0 }.takeIf { engineCoveredMs > 0 },
            TripCoverage(selected.sumOf { it.speedCoverage.coveredMs }, duration), TripCoverage(engineCoveredMs, duration))
    }

    private fun gaps(events: List<TripEvent>, duration: Long): List<Interval> = buildList {
        var gapStart: Long? = null
        for (event in events.sortedWith(compareBy(TripEvent::offsetMs, TripEvent::id))) {
            val time = event.offsetMs.coerceIn(0, duration)
            when (event.kind) {
                "gap" -> if (gapStart == null) gapStart = time
                "resume" -> {
                    add(Interval(gapStart ?: time, time))
                    gapStart = null
                }
            }
        }
        gapStart?.let { add(Interval(it, duration)) }
    }

    private fun valid(sample: Sample, pid: Pid): Boolean = sample.unit == pid.unit && when (pid) {
        Pid.SPEED -> sample.value in 0.0..255.0
        Pid.RPM -> sample.value in 0.0..16383.75
        Pid.TEMP -> sample.value in -40.0..215.0
        else -> false
    }

    private fun pairs(samples: List<Sample>, pid: Pid, gaps: List<Interval>): List<Pairing> = buildList {
        var gapIndex = 0
        for (index in 1 until samples.size) {
            val pair = Pairing(samples[index - 1], samples[index])
            if (pair.duration !in 1..PID_FRESHNESS_MS || !valid(pair.left, pid) || !valid(pair.right, pid)) continue
            while (gapIndex < gaps.size && gaps[gapIndex].to <= pair.from) gapIndex++
            if (gapIndex < gaps.size && gaps[gapIndex].from < pair.to) continue
            add(pair)
        }
    }

    private fun idle(speed: List<Pairing>, engine: List<Pairing>): Pair<Long, Long> {
        var covered = 0L
        var idling = 0L
        var i = 0
        var j = 0
        while (i < speed.size && j < engine.size) {
            val velocity = speed[i]
            val rpm = engine[j]
            val overlap = minOf(velocity.to, rpm.to) - maxOf(velocity.from, rpm.from)
            if (overlap > 0) {
                covered += overlap
                if (velocity.left.value == 0.0 && velocity.right.value == 0.0 && rpm.left.value > 0) idling += overlap
            }
            if (velocity.to <= rpm.to) i++
            if (rpm.to <= velocity.to) j++
        }
        return idling to covered
    }
}
