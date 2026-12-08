package ua.playauto

import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.ensureActive
import java.time.LocalDate
import kotlin.coroutines.CoroutineContext

internal fun validateProfileRows(db: SupportSQLiteDatabase, sequences: Map<String, Long>, cancellation: CoroutineContext) {
    fun reject(sql: String) {
        cancellation.ensureActive()
        db.query(sql).use { require(!it.moveToFirst()) { "Архів містить некоректні записи або зв’язки." } }
    }
    require(ProfileRecords.counts(db).getValue("Vehicle") == 1L)
    val zone = ProfileRecords.zone(db)
    require(zone in reportingZoneIds) { "Невідома звітна часова зона." }
    reject("PRAGMA foreign_key_check")
    for (table in ProfileRecords.tables.filter { it.generated }) {
        reject("SELECT 1 FROM ${table.name} WHERE id <= 0 OR id > ${sequences[table.name] ?: 0L} LIMIT 1")
    }
    reject("""SELECT 1 FROM Trip WHERE openSlot IS NOT NULL OR endedAtUtc IS NULL OR endReason IS NULL
        OR status NOT IN ('completed', 'interrupted') OR durationMs < 0 OR count < 0 OR gaps < 0 LIMIT 1""")
    reject("""SELECT 1 FROM Sample s JOIN Trip t ON t.id = s.tripId
        WHERE s.sequence < 0 OR s.sequence >= t.count OR s.offsetMs < 0 OR s.offsetMs > t.durationMs LIMIT 1""")
    reject("""SELECT 1 FROM Trip t LEFT JOIN (SELECT tripId, count(*) AS total FROM Sample GROUP BY tripId) s
        ON t.id = s.tripId WHERE t.count != coalesce(s.total, 0) LIMIT 1""")
    val telemetry = Pid.entries.joinToString(" OR ") { "(pid = '${it.name}' AND unit = '${it.unit}')" }
    reject("SELECT 1 FROM Sample WHERE NOT ($telemetry) LIMIT 1")
    reject("SELECT 1 FROM TripEvent WHERE offsetMs < 0 OR kind NOT IN ('gap', 'resume', 'error', 'end') LIMIT 1")
    val sources = MileageSource.entries.joinToString { "'${it.name}'" }
    reject("SELECT 1 FROM OdometerReading WHERE meters < 0 OR source NOT IN ($sources) LIMIT 1")
    reject("""SELECT 1 FROM FuelEntry f LEFT JOIN OdometerReading o ON f.odometerReadingId = o.id
        WHERE milliliters <= 0 OR nominalPriceMillis < 0 OR paidMinor < 0 OR discountMinor < 0
        OR odometerMeters < 0 OR fullTank NOT IN (0, 1)
        OR (o.id IS NOT NULL AND (o.vehicleId != f.vehicleId OR o.measuredAtUtc != f.measuredAtUtc
        OR f.odometerMeters IS NULL OR f.odometerMeters != o.meters OR o.source NOT IN ('MANUAL', 'OBD'))) LIMIT 1""")
    val categories = MaintenanceCategory.entries.joinToString { "'${it.name}'" }
    val firstDay = LocalDate.of(1, 1, 1).toEpochDay()
    val lastDay = LocalDate.of(9999, 12, 31).toEpochDay()
    reject("""SELECT 1 FROM MaintenanceEntry WHERE performedEpochDay NOT BETWEEN $firstDay AND $lastDay
        OR odometerMeters < 0 OR laborMinor < 0 OR totalMinor < 0 OR category NOT IN ($categories) LIMIT 1""")
    reject("SELECT 1 FROM MaintenancePart WHERE costMinor < 0 LIMIT 1")
    reject("""SELECT 1 FROM MaintenanceEntry e LEFT JOIN
        (SELECT maintenanceEntryId, sum(costMinor) AS costs FROM MaintenancePart GROUP BY maintenanceEntryId) p
        ON e.id = p.maintenanceEntryId WHERE e.totalMinor != e.laborMinor + coalesce(p.costs, 0) LIMIT 1""")
    db.query("""SELECT id, vehicleId, title, dueEpochDay, dueMeters, intervalDays, intervalMeters, notified FROM ReminderPlan""").use {
        fun nullableLong(index: Int) = if (it.isNull(index)) null else it.getLong(index)
        while (it.moveToNext()) {
            cancellation.ensureActive()
            require(it.getLong(7) in 0L..1L)
            ReminderRules.validate(ReminderPlan(it.getLong(0), it.getLong(1), it.getString(2),
                nullableLong(3), nullableLong(4), nullableLong(5), nullableLong(6)))
        }
    }
    db.query("SELECT monthEpochDay FROM MonthlyGoal").use {
        while (it.moveToNext()) {
            cancellation.ensureActive()
            val day = it.getLong(0)
            require(day in firstDay..lastDay && LocalDate.ofEpochDay(day).dayOfMonth == 1)
        }
    }
    reject("""SELECT 1 FROM MonthlyGoal WHERE mileageLimitMeters < 0 OR fuelBudgetMinor < 0 OR maintenanceBudgetMinor < 0
        OR totalBudgetMinor < 0 OR consumptionMillilitersPer100Km < 0 OR priceMillisPerLiter < 0 OR
        coalesce(mileageLimitMeters, fuelBudgetMinor, maintenanceBudgetMinor, totalBudgetMinor,
            consumptionMillilitersPer100Km, priceMillisPerLiter) IS NULL LIMIT 1""")
    for (table in listOf("FuelEntry", "MaintenanceEntry", "MonthlyGoal")) {
        db.query("SELECT DISTINCT currency FROM $table").use { while (it.moveToNext()) Fuel.currencyScale(it.getString(0)) }
    }
}
