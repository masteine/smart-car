package ua.playauto

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

internal const val ACTIVE_VEHICLE_ID = 1L

@Entity
internal data class Vehicle(
    @PrimaryKey val id: Long = ACTIVE_VEHICLE_ID,
    val name: String,
    val zoneId: String
)

// Only verified odometer values are actual anchors. Distance estimates are not odometer readings.
internal enum class MileageSource { MANUAL, OBD, SPEED, GPS }

@Entity(
    indices = [Index(value = ["vehicleId", "measuredAtUtc"], unique = true)],
    foreignKeys = [ForeignKey(entity = Vehicle::class, parentColumns = ["id"], childColumns = ["vehicleId"])]
)
internal data class OdometerReading(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val vehicleId: Long = ACTIVE_VEHICLE_ID,
    val measuredAtUtc: Long,
    val meters: Long,
    val source: MileageSource = MileageSource.MANUAL
)

@Dao
internal interface MileageDao {
    @Query("SELECT * FROM Vehicle WHERE id = :vehicleId")
    fun vehicle(vehicleId: Long): Flow<Vehicle>

    @Query("UPDATE Vehicle SET zoneId = :zoneId WHERE id = :vehicleId")
    suspend fun setZone(vehicleId: Long, zoneId: String)

    @Query("SELECT * FROM OdometerReading WHERE vehicleId = :vehicleId ORDER BY measuredAtUtc DESC")
    fun readings(vehicleId: Long): Flow<List<OdometerReading>>

    @Query("SELECT * FROM OdometerReading WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun find(vehicleId: Long, id: Long): OdometerReading?

    @Query("SELECT * FROM OdometerReading WHERE vehicleId = :vehicleId AND measuredAtUtc = :utc AND id != :excluded")
    suspend fun at(vehicleId: Long, utc: Long, excluded: Long): OdometerReading?

    @Query("SELECT * FROM OdometerReading WHERE vehicleId = :vehicleId AND measuredAtUtc < :utc AND id != :excluded ORDER BY measuredAtUtc DESC LIMIT 1")
    suspend fun previous(vehicleId: Long, utc: Long, excluded: Long): OdometerReading?

    @Query("SELECT * FROM OdometerReading WHERE vehicleId = :vehicleId AND measuredAtUtc > :utc AND id != :excluded ORDER BY measuredAtUtc LIMIT 1")
    suspend fun next(vehicleId: Long, utc: Long, excluded: Long): OdometerReading?

    @Insert
    suspend fun insert(reading: OdometerReading): Long

    @Update
    suspend fun update(reading: OdometerReading)

    @Query("DELETE FROM OdometerReading WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun delete(vehicleId: Long, id: Long)
}

internal class MileageRepository(private val db: TripDatabase) {
    private val dao = db.mileage()

    fun vehicle(): Flow<Vehicle> = dao.vehicle(ACTIVE_VEHICLE_ID)
    fun readings(): Flow<List<OdometerReading>> = dao.readings(ACTIVE_VEHICLE_ID)

    suspend fun setZone(zoneId: String) = db.profileWrites.write {
        require(zoneId in reportingZoneIds) { "Оберіть дійсну часову зону IANA." }
        dao.setZone(ACTIVE_VEHICLE_ID, zoneId)
    }

    /** Validate and commit together, including edits that change the reading's position in time. */
    suspend fun save(measuredAtUtc: Long, meters: Long, id: Long? = null): Long = db.profileTransaction {
        saveInTransaction(measuredAtUtc, meters, id)
    }

    /** Shares the same transaction as a fuel entry; never call outside a database transaction. */
    internal suspend fun saveInTransaction(measuredAtUtc: Long, meters: Long, id: Long? = null): Long {
        require(meters >= 0) { "Показник одометра не може бути від’ємним." }
        require(measuredAtUtc <= System.currentTimeMillis()) { "Фактичний показник не може бути з майбутнього." }
        val old = id?.let { requireNotNull(dao.find(ACTIVE_VEHICLE_ID, it)) { "Показник більше не існує." } }
        val excluded = old?.id ?: 0L
        val same = dao.at(ACTIVE_VEHICLE_ID, measuredAtUtc, excluded)
        if (same != null) {
            require(same.meters == meters) { "На цей момент уже є інший показник. Виправте час або значення." }
            require(old == null) { "На цей момент уже є показник. Виберіть інший час." }
            require(same.source == MileageSource.MANUAL || same.source == MileageSource.OBD) {
                "На цей момент є оцінка, а не фактичний показник одометра."
            }
            return same.id
        }
        val previous = dao.previous(ACTIVE_VEHICLE_ID, measuredAtUtc, excluded)
        val next = dao.next(ACTIVE_VEHICLE_ID, measuredAtUtc, excluded)
        require(previous == null || meters >= previous.meters) { "Показник менший за попередній." }
        require(next == null || meters <= next.meters) { "Показник більший за наступний." }
        val value = OdometerReading(id = excluded, measuredAtUtc = measuredAtUtc, meters = meters)
        return if (old == null) dao.insert(value) else {
            dao.update(value)
            // A corrected journal value is also reflected in linked purchases. Moving a
            // measurement in time cannot silently move the purchase itself: detach the link.
            if (old.measuredAtUtc == measuredAtUtc) db.fuel().correctOdometer(old.id, meters)
            else db.fuel().detachOdometer(old.id)
            old.id
        }
    }

    suspend fun delete(id: Long) = db.profileTransaction { dao.delete(ACTIVE_VEHICLE_ID, id) }
}
