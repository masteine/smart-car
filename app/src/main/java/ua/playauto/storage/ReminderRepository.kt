package ua.playauto

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.time.Clock
import java.time.LocalDate

/** Calendar deadlines use an ISO local date in the car's reporting zone, never a UTC day. */
@Entity(
    indices = [Index("vehicleId")],
    foreignKeys = [ForeignKey(entity = Vehicle::class, parentColumns = ["id"], childColumns = ["vehicleId"])]
)
internal data class ReminderPlan(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val vehicleId: Long = ACTIVE_VEHICLE_ID,
    val title: String,
    val dueEpochDay: Long? = null,
    val dueMeters: Long? = null,
    val intervalDays: Long? = null,
    val intervalMeters: Long? = null,
    val notified: Boolean = false
)

@Dao
internal interface ReminderDao {
    @Query("SELECT * FROM ReminderPlan WHERE vehicleId = :vehicleId ORDER BY id")
    fun plans(vehicleId: Long): Flow<List<ReminderPlan>>

    @Query("SELECT * FROM ReminderPlan WHERE vehicleId = :vehicleId ORDER BY id")
    suspend fun all(vehicleId: Long): List<ReminderPlan>

    @Query("SELECT * FROM ReminderPlan WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun find(vehicleId: Long, id: Long): ReminderPlan?

    @Query("SELECT zoneId FROM Vehicle WHERE id = :vehicleId")
    suspend fun zone(vehicleId: Long): String

    @Query("""SELECT meters FROM OdometerReading WHERE vehicleId = :vehicleId
        AND source IN ('MANUAL', 'OBD') ORDER BY measuredAtUtc DESC, id DESC LIMIT 1""")
    suspend fun latestMeters(vehicleId: Long): Long?

    @Insert
    suspend fun insert(plan: ReminderPlan): Long

    @Update
    suspend fun update(plan: ReminderPlan)

    @Query("DELETE FROM ReminderPlan WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun delete(vehicleId: Long, id: Long)

    @Query("UPDATE ReminderPlan SET notified = 1 WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun markNotified(vehicleId: Long, id: Long)
}

internal fun createReminderTable(db: SupportSQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS ReminderPlan (
        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
        vehicleId INTEGER NOT NULL, title TEXT NOT NULL, dueEpochDay INTEGER,
        dueMeters INTEGER, intervalDays INTEGER, intervalMeters INTEGER, notified INTEGER NOT NULL,
        FOREIGN KEY(vehicleId) REFERENCES Vehicle(id) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
    db.execSQL("CREATE INDEX index_ReminderPlan_vehicleId ON ReminderPlan(vehicleId)")
}

internal enum class ReminderStatus(val label: String) {
    UNKNOWN("Немає підтвердженого одометра"),
    UPCOMING("Наближається"),
    DUE("Термін настав"),
    OVERDUE("Прострочено"),
    OK("Заплановано")
}

internal object ReminderRules {
    const val NEAR_DAYS = 7L
    const val NEAR_METERS = 500_000L
    private val firstDay = LocalDate.of(1, 1, 1).toEpochDay()
    private val lastDay = LocalDate.of(9999, 12, 31).toEpochDay()

    fun validate(plan: ReminderPlan) {
        require(plan.vehicleId == ACTIVE_VEHICLE_ID && plan.id >= 0) { "Оберіть активне авто." }
        require(plan.title.isNotBlank()) { "Вкажіть назву обслуговування." }
        val date = plan.dueEpochDay
        val meters = plan.dueMeters
        if (date != null) {
            require(date in firstDay..lastDay && meters == null && plan.intervalMeters == null &&
                plan.intervalDays != null && plan.intervalDays in 1L..(lastDay - firstDay)) { "Вкажіть дату та додатний інтервал у днях." }
        } else {
            require(meters != null && meters >= 0 && plan.intervalDays == null &&
                plan.intervalMeters != null && plan.intervalMeters > 0) { "Вкажіть пробіг та додатний інтервал." }
        }
    }

    fun latestMeters(readings: List<OdometerReading>): Long? = readings.asSequence()
        .filter { it.vehicleId == ACTIVE_VEHICLE_ID && (it.source == MileageSource.MANUAL || it.source == MileageSource.OBD) }
        .maxWithOrNull(compareBy({ it.measuredAtUtc }, { it.id }))?.meters

    fun status(plan: ReminderPlan, today: LocalDate, odometerMeters: Long?): ReminderStatus {
        val remaining = if (plan.dueEpochDay != null) plan.dueEpochDay - today.toEpochDay()
        else (plan.dueMeters ?: return ReminderStatus.UNKNOWN) - (odometerMeters ?: return ReminderStatus.UNKNOWN)
        val near = if (plan.dueEpochDay != null) NEAR_DAYS else NEAR_METERS
        return when {
            remaining < 0 -> ReminderStatus.OVERDUE
            remaining == 0L -> ReminderStatus.DUE
            remaining <= near -> ReminderStatus.UPCOMING
            else -> ReminderStatus.OK
        }
    }

    /** A new interval starts at the actual completion, including early or late maintenance. */
    fun next(plan: ReminderPlan, today: LocalDate, odometerMeters: Long?): ReminderPlan {
        validate(plan)
        val next = if (plan.dueEpochDay != null) {
            plan.copy(dueEpochDay = Math.addExact(today.toEpochDay(), requireNotNull(plan.intervalDays)), notified = false)
        } else {
            requireNotNull(odometerMeters) { "Додайте фактичний показник одометра для відмітки виконання." }
            val due = try { Math.addExact(odometerMeters, requireNotNull(plan.intervalMeters)) }
            catch (_: ArithmeticException) { throw IllegalArgumentException("Наступний пробіг перевищує допустиме значення.") }
            plan.copy(dueMeters = due, notified = false)
        }
        validate(next)
        return next
    }
}

internal class ReminderRepository(
    private val db: TripDatabase,
    private val clock: Clock = Clock.systemUTC(),
    private val cancelNotification: (Long) -> Unit = {}
) {
    private val dao = db.reminders()

    fun plans(): Flow<List<ReminderPlan>> = dao.plans(ACTIVE_VEHICLE_ID)

    private fun sameDeadline(a: ReminderPlan, b: ReminderPlan): Boolean =
        a.dueEpochDay == b.dueEpochDay && a.dueMeters == b.dueMeters

    // Notification publication changes only transient delivery state, not the form's fields.
    private fun checkExpected(expected: ReminderPlan?, current: ReminderPlan?) {
        require(expected == null || current != null && expected.copy(notified = current.notified) == current) {
            "План змінився. Відкрийте його ще раз."
        }
    }

    suspend fun save(plan: ReminderPlan, expected: ReminderPlan? = null): Long = db.profileWrites.write {
        ReminderRules.validate(plan)
        var obsolete = false
        val id = db.withTransaction {
            val old = if (plan.id == 0L) null else requireNotNull(dao.find(ACTIVE_VEHICLE_ID, plan.id)) {
                "План більше не існує."
            }
            checkExpected(expected, old)
            val saved = plan.copy(title = plan.title.trim(), notified = old != null && sameDeadline(old, plan) && old.notified)
            if (old == null) dao.insert(saved) else {
                obsolete = !sameDeadline(old, saved)
                dao.update(saved)
                old.id
            }
        }
        if (obsolete) dismiss(id)
        id
    }

    suspend fun complete(id: Long, expected: ReminderPlan? = null): Unit = db.profileWrites.write {
        db.withTransaction {
            val old = requireNotNull(dao.find(ACTIVE_VEHICLE_ID, id)) { "План більше не існує." }
            checkExpected(expected, old)
            val today = LocalDate.now(clock.withZone(reportingZone(dao.zone(ACTIVE_VEHICLE_ID))))
            dao.update(ReminderRules.next(old, today, dao.latestMeters(ACTIVE_VEHICLE_ID)))
        }
        dismiss(id)
    }

    suspend fun delete(id: Long): Unit = db.profileWrites.write {
        db.withTransaction { dao.delete(ACTIVE_VEHICLE_ID, id) }
        dismiss(id)
    }

    private fun dismiss(id: Long) {
        // A platform failure must not invalidate the already committed user edit.
        try { cancelNotification(id) } catch (_: RuntimeException) { }
    }

    /**
     * A denied permission/channel never consumes the due deadline. On a successful post, persist
     * its delivered bit. Transaction serialization prevents concurrent triggers from posting
     * twice; Android publication also uses a stable tag and onlyAlertOnce for crash-window retries.
     */
    suspend fun checkDue(canNotify: () -> Boolean, deliver: (ReminderPlan, ReminderStatus) -> Boolean): Set<Long> =
        db.profileWrites.write {
            if (!canNotify()) return@write emptySet()
            db.withTransaction {
                val today = LocalDate.now(clock.withZone(reportingZone(dao.zone(ACTIVE_VEHICLE_ID))))
                val meters = dao.latestMeters(ACTIVE_VEHICLE_ID)
                val sent = mutableSetOf<Long>()
                for (plan in dao.all(ACTIVE_VEHICLE_ID).filterNot { it.notified }) {
                    val status = ReminderRules.status(plan, today, meters)
                    if (status in setOf(ReminderStatus.DUE, ReminderStatus.OVERDUE) && canNotify() && deliver(plan, status)) {
                        dao.markNotified(ACTIVE_VEHICLE_ID, plan.id)
                        sent.add(plan.id)
                    }
                }
                sent.toSet()
            }
        }
}
