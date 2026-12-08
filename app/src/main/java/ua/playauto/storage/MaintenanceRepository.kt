package ua.playauto

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.LocalDate

internal enum class MaintenanceCategory(val label: String) {
    ENGINE("Двигун"), TIMING("ГРМ"), TRANSMISSION("Коробка передач"), SUSPENSION("Підвіска"),
    STEERING("Рульове керування"), BRAKES("Гальмівна система"), ELECTRICAL("Електрика"),
    TIRES("Шини та диски"), AC("Кондиціонер"), OIL_FILTERS("Мастило та фільтри"),
    INSURANCE("Страхування"), WASH("Мийка"), OTHER("Інші витрати")
}

/** The stored total is derived from the work and all parts in the same transaction. */
@Entity(
    indices = [Index(value = ["vehicleId", "performedEpochDay"])],
    foreignKeys = [ForeignKey(entity = Vehicle::class, parentColumns = ["id"], childColumns = ["vehicleId"])]
)
internal data class MaintenanceEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val vehicleId: Long = ACTIVE_VEHICLE_ID,
    val performedEpochDay: Long,
    val odometerMeters: Long,
    val category: MaintenanceCategory,
    val title: String,
    val laborMinor: Long,
    val currency: String,
    val station: String = "",
    val comment: String = "",
    val totalMinor: Long = 0
)

@Entity(
    indices = [Index("maintenanceEntryId")],
    foreignKeys = [ForeignKey(entity = MaintenanceEntry::class, parentColumns = ["id"],
        childColumns = ["maintenanceEntryId"], onDelete = ForeignKey.CASCADE)]
)
internal data class MaintenancePart(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val maintenanceEntryId: Long = 0,
    val name: String,
    val manufacturer: String = "",
    val costMinor: Long
)

internal data class MaintenanceRecord(
    @Embedded val entry: MaintenanceEntry,
    @Relation(parentColumn = "id", entityColumn = "maintenanceEntryId") val parts: List<MaintenancePart>,
    @Relation(parentColumn = "id", entityColumn = "maintenanceEntryId") val attachments: List<Attachment>
) {
    internal fun ordered() = copy(parts = parts.sortedBy { it.id }, attachments = attachments.sortedBy { it.id })
}

@Dao
internal interface MaintenanceDao {
    @Transaction
    @Query("SELECT * FROM MaintenanceEntry WHERE vehicleId = :vehicleId ORDER BY performedEpochDay DESC, id DESC")
    fun entries(vehicleId: Long): Flow<List<MaintenanceRecord>>

    @Transaction
    @Query("SELECT * FROM MaintenanceEntry WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun find(vehicleId: Long, id: Long): MaintenanceRecord?

    @Query("SELECT zoneId FROM Vehicle WHERE id = :vehicleId")
    suspend fun zoneId(vehicleId: Long): String

    @Insert suspend fun insert(entry: MaintenanceEntry): Long
    @Update suspend fun update(entry: MaintenanceEntry)
    @Insert suspend fun insert(parts: List<MaintenancePart>)

    @Query("DELETE FROM MaintenancePart WHERE maintenanceEntryId = :id")
    suspend fun deleteParts(id: Long)

    @Query("DELETE FROM MaintenanceEntry WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun delete(vehicleId: Long, id: Long)
}

internal class MaintenanceRepository(private val db: TripDatabase, private val store: AttachmentStore) {
    private val dao = db.maintenance()
    private val attachments = db.attachments()

    fun entries(): Flow<List<MaintenanceRecord>> = dao.entries(ACTIVE_VEHICLE_ID)
        .map { rows -> rows.map(MaintenanceRecord::ordered) }

    suspend fun find(id: Long): MaintenanceRecord? = dao.find(ACTIVE_VEHICLE_ID, id)?.ordered()

    /** Explicit final attachment list: current owned files stay, new drafts attach, omitted files are removed. */
    suspend fun save(entry: MaintenanceEntry, parts: List<MaintenancePart>, attachmentIds: List<String>,
                     expected: MaintenanceRecord? = null): Long = store.mutate {
        require(entry.vehicleId == ACTIVE_VEHICLE_ID && entry.id >= 0) { "Оберіть активне авто." }
        val date = runCatching { LocalDate.ofEpochDay(entry.performedEpochDay) }.getOrNull()
        require(date != null && date.year in 1..9999) { "Вкажіть дійсну дату роботи." }
        require(entry.odometerMeters >= 0) { "Пробіг не може бути від’ємним." }
        require(entry.title.isNotBlank()) { "Вкажіть назву роботи." }
        Fuel.currencyScale(entry.currency)
        val cleanParts = parts.map {
            require(it.name.isNotBlank()) { "Вкажіть назву кожної запчастини." }
            it.copy(id = 0, maintenanceEntryId = 0, name = it.name.trim(), manufacturer = it.manufacturer.trim())
        }
        val total = maintenanceTotal(entry.laborMinor, cleanParts.map { it.costMinor })
        require(attachmentIds.distinct().size == attachmentIds.size) { "Вкладення повторюється." }

        val (id, removed) = db.withTransaction {
            val old = if (entry.id == 0L) null else requireNotNull(dao.find(entry.vehicleId, entry.id)?.ordered()) {
                "Запис більше не існує."
            }
            require(entry.performedEpochDay == old?.entry?.performedEpochDay ||
                date <= LocalDate.now(reportingZone(dao.zoneId(entry.vehicleId)))) { "Виконана робота не може бути з майбутнього." }
            require(expected == null || expected.ordered() == old) { "Запис змінився. Відкрийте його ще раз." }
            val docs = attachmentIds.map { attachmentId ->
                requireNotNull(attachments.find(attachmentId)) { "Вкладення недоступне. Виберіть файл ще раз." }
                    .also { store.requireMaintenance(it, old?.entry?.id) }
            }
            val saved = entry.copy(title = entry.title.trim(), station = entry.station.trim(),
                comment = entry.comment.trim(), totalMinor = total)
            val id = if (old == null) dao.insert(saved) else {
                dao.update(saved)
                dao.deleteParts(old.entry.id)
                old.entry.id
            }
            dao.insert(cleanParts.map { it.copy(maintenanceEntryId = id) })
            val removed = old?.attachments.orEmpty().filter { it.id !in attachmentIds }
            for (row in removed) attachments.deleteForMaintenance(row.id, id)
            for (doc in docs) {
                if (doc.maintenanceEntryId == null) check(attachments.attachMaintenance(doc.id, id) == 1) {
                    "Вкладення вже використано."
                }
            }
            id to removed
        }
        removed.forEach(store::removeFile)
        id
    }

    /** Does not modify confirmed odometer observations, fuel purchases or historical trips. */
    suspend fun delete(id: Long): Unit = store.mutate {
        val removed = db.withTransaction {
            val old = dao.find(ACTIVE_VEHICLE_ID, id)
            if (old == null) emptyList() else {
                dao.delete(ACTIVE_VEHICLE_ID, id)
                old.attachments
            }
        }
        removed.forEach(store::removeFile)
    }
}

internal fun maintenanceTotal(laborMinor: Long, partCosts: List<Long>): Long {
    require(laborMinor >= 0 && partCosts.all { it >= 0 }) { "Вартість не може бути від’ємною." }
    return try {
        partCosts.fold(laborMinor, Math::addExact)
    } catch (_: ArithmeticException) {
        throw IllegalArgumentException("Загальна вартість перевищує допустиму суму.")
    }
}
