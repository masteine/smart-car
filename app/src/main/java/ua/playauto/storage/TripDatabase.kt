package ua.playauto

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

data class Summary(
    val id: Long,
    val startedAtUtc: Long,
    val durationMs: Long,
    val startSource: String,
    val endReason: String?,
    val rpm: Double?,
    val speed: Double?,
    val temp: Double?,
    val count: Long,
    val gaps: Long
)

// SQLite allows multiple NULLs in a unique index. Only the active trip occupies slot 1.
@Entity(
    indices = [Index(value = ["openSlot"], unique = true), Index("vehicleId")],
    foreignKeys = [ForeignKey(entity = Vehicle::class, parentColumns = ["id"], childColumns = ["vehicleId"])]
)
internal data class Trip(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startedAtUtc: Long,
    val startSource: String,
    val endedAtUtc: Long? = null,
    val durationMs: Long = 0,
    val status: String = "recording",
    val endReason: String? = null,
    val openSlot: Int? = 1,
    val rpm: Double? = null,
    val speed: Double? = null,
    val temp: Double? = null,
    val count: Long = 0,
    val gaps: Long = 0,
    val vehicleId: Long = ACTIVE_VEHICLE_ID
)

@Entity(
    primaryKeys = ["tripId", "sequence"],
    foreignKeys = [ForeignKey(
        entity = Trip::class, parentColumns = ["id"], childColumns = ["tripId"],
        onDelete = ForeignKey.CASCADE
    )]
)
internal data class Sample(
    val tripId: Long,
    val sequence: Long,
    val offsetMs: Long,
    val pid: String,
    val value: Double,
    val unit: String
)

@Entity(
    indices = [Index("tripId")],
    foreignKeys = [ForeignKey(
        entity = Trip::class, parentColumns = ["id"], childColumns = ["tripId"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class TripEvent(
    val tripId: Long,
    val offsetMs: Long,
    val kind: String,
    val reason: String,
    @PrimaryKey(autoGenerate = true) val id: Long = 0
)

@Dao
internal interface TripDao {
    @Query("SELECT * FROM Trip WHERE openSlot = 1")
    suspend fun active(): Trip?

    @Insert
    suspend fun insert(trip: Trip): Long

    @Insert
    suspend fun insert(sample: Sample)

    @Insert
    suspend fun insert(event: TripEvent)

    @Update
    suspend fun update(trip: Trip)

    @Query("DELETE FROM Trip WHERE id = :id AND openSlot IS NULL")
    suspend fun deleteClosed(id: Long)

    @Query("""
        SELECT id, startedAtUtc, durationMs, startSource, endReason, rpm, speed, temp, count, gaps
        FROM Trip ORDER BY id DESC
    """)
    fun history(): Flow<List<Summary>>

    @Query("SELECT id FROM Trip WHERE vehicleId = :vehicleId AND openSlot IS NULL ORDER BY id")
    fun closedIds(vehicleId: Long): Flow<List<Long>>

    @Query("SELECT * FROM Trip WHERE id = :id AND openSlot IS NULL")
    suspend fun closed(id: Long): Trip?

    @Query("SELECT * FROM Sample WHERE tripId = :id AND pid IN ('SPEED', 'RPM', 'TEMP') ORDER BY sequence")
    suspend fun analyticsSamples(id: Long): List<Sample>

    @Query("SELECT * FROM TripEvent WHERE tripId = :id ORDER BY id")
    suspend fun events(id: Long): List<TripEvent>

    @Query("""
        SELECT COUNT(DISTINCT (offsetMs / 10000)) FROM Sample
        WHERE tripId = :id AND offsetMs < :parkingOffsetMs
    """)
    suspend fun occupiedWindows(id: Long, parkingOffsetMs: Long): Long
}

@Database(
    entities = [Trip::class, Sample::class, TripEvent::class, Vehicle::class, OdometerReading::class,
        FuelEntry::class, Attachment::class, MaintenanceEntry::class, MaintenancePart::class, ReminderPlan::class,
        MonthlyGoal::class, ProfileRevision::class],
    version = 7, exportSchema = true
)
internal abstract class TripDatabase : RoomDatabase() {
    internal val profileWrites = ProfileWrites()
    abstract fun trips(): TripDao
    abstract fun mileage(): MileageDao
    abstract fun fuel(): FuelDao
    abstract fun attachments(): AttachmentDao
    abstract fun maintenance(): MaintenanceDao
    abstract fun reminders(): ReminderDao
    abstract fun goals(): MonthlyGoalDao
    abstract fun profileRevision(): ProfileRevisionDao

    companion object {
        fun builder(context: Context, name: String = "trips.db") =
            Room.databaseBuilder(context.applicationContext, TripDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                .addCallback(object : Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        seedVehicle(db)
                        createAttachmentOwnerGuards(db)
                    }
                })
    }
}
