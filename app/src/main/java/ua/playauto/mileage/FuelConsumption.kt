package ua.playauto

import java.math.BigDecimal
import java.math.MathContext
import java.time.ZoneId

internal data class FuelConsumption(
    val litersPer100Km: BigDecimal?,
    val cycles: Int,
    val countedPurchases: Int,
    val purchases: Int,
    val distanceMeters: BigDecimal,
    val coveredMillis: Long,
    val periodMillis: Long,
    val rejectedCycles: Int,
    val crossingCycles: Int,
    val unclosedPurchases: Int
) {
    companion object {
        fun measure(fuel: List<FuelEntry>, readings: List<OdometerReading>, zone: ZoneId,
                    range: AnalyticsRange): FuelConsumption {
            val first = range.first.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = range.last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val entries = fuel.sortedWith(compareBy<FuelEntry> { it.measuredAtUtc }.thenBy { it.id })
            val odometer = readings.associateBy { it.id }
            val full = entries.indices.filter { entries[it].fullTank }
            val purchases = entries.count { it.measuredAtUtc in first until end }
            val lastFull = full.lastOrNull { entries[it].measuredAtUtc < end } ?: -1
            val unclosed = entries.subList(lastFull + 1, entries.size).count { it.measuredAtUtc in first until end }
            var cycles = 0
            var rejected = 0
            var crossing = 0
            var counted = 0
            var meters = BigDecimal.ZERO
            var milliliters = BigDecimal.ZERO
            var covered = 0L
            for ((start, finish) in full.zipWithNext()) {
                val opening = entries[start]
                val closing = entries[finish]
                if (opening.measuredAtUtc >= end || closing.measuredAtUtc < first) continue
                if (opening.measuredAtUtc < first || closing.measuredAtUtc >= end) {
                    crossing++
                    continue
                }
                val from = opening.confirmedMeters(odometer)
                val to = closing.confirmedMeters(odometer)
                val segment = entries.subList(start + 1, finish + 1)
                if (from == null || to == null || to <= from ||
                    !segment.isConsistent(opening, from, to, odometer) ||
                    (start > 0 && entries[start - 1].measuredAtUtc == opening.measuredAtUtc) ||
                    (finish + 1 < entries.size && entries[finish + 1].measuredAtUtc == closing.measuredAtUtc)
                ) {
                    rejected++
                    continue
                }
                cycles++
                meters += BigDecimal.valueOf(to - from)
                milliliters += segment.fold(BigDecimal.ZERO) { sum, entry -> sum + BigDecimal.valueOf(entry.milliliters) }
                counted += segment.size
                covered += closing.measuredAtUtc - opening.measuredAtUtc
            }
            val rate = if (cycles > 0) milliliters.movePointRight(2).divide(meters, MathContext.DECIMAL128) else null
            return FuelConsumption(rate, cycles, counted, purchases, meters, covered, end - first, rejected, crossing, unclosed)
        }

        private fun FuelEntry.confirmedMeters(readings: Map<Long, OdometerReading>): Long? =
            readings[odometerReadingId]?.takeIf {
                it.vehicleId == vehicleId && it.measuredAtUtc == measuredAtUtc && it.meters == odometerMeters &&
                    (it.source == MileageSource.MANUAL || it.source == MileageSource.OBD)
            }?.meters

        private fun List<FuelEntry>.isConsistent(opening: FuelEntry, from: Long, to: Long,
                                                 readings: Map<Long, OdometerReading>): Boolean {
            var previousUtc = opening.measuredAtUtc
            var previousMeters = from
            for (entry in this) {
                if (entry.measuredAtUtc <= previousUtc || entry.milliliters <= 0 ||
                    entry.vehicleId != opening.vehicleId ||
                    !entry.fuelType.trim().equals(opening.fuelType.trim(), ignoreCase = true) ||
                    (entry.odometerReadingId != null && entry.confirmedMeters(readings) == null)) return false
                previousUtc = entry.measuredAtUtc
                entry.odometerMeters?.let {
                    if (it !in previousMeters..to) return false
                    previousMeters = it
                }
            }
            return true
        }
    }
}
