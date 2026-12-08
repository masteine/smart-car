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
import kotlinx.coroutines.flow.Flow
import java.util.Locale

/** Amounts are exact minor currency units; quantity and nominal price use a scale of 3. */
@Entity(
    indices = [Index(value = ["vehicleId", "measuredAtUtc"]), Index("odometerReadingId")],
    foreignKeys = [
        ForeignKey(entity = Vehicle::class, parentColumns = ["id"], childColumns = ["vehicleId"]),
        ForeignKey(entity = OdometerReading::class, parentColumns = ["id"], childColumns = ["odometerReadingId"],
            onDelete = ForeignKey.SET_NULL)
    ]
)
internal data class FuelEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val vehicleId: Long = ACTIVE_VEHICLE_ID,
    val measuredAtUtc: Long,
    val station: String,
    val fuelType: String,
    val milliliters: Long,
    val nominalPriceMillis: Long,
    val paidMinor: Long,
    val discountMinor: Long = 0,
    val currency: String,
    val odometerMeters: Long? = null,
    val odometerReadingId: Long? = null,
    val fullTank: Boolean = false,
    val comment: String = ""
)

@Dao
internal interface FuelDao {
    @Query("SELECT * FROM FuelEntry WHERE vehicleId = :vehicleId ORDER BY measuredAtUtc DESC, id DESC")
    fun entries(vehicleId: Long): Flow<List<FuelEntry>>

    @Query("SELECT * FROM FuelEntry WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun find(vehicleId: Long, id: Long): FuelEntry?

    @Query("""SELECT * FROM FuelEntry WHERE vehicleId = :vehicleId AND id != :excludeId
        AND measuredAtUtc BETWEEN :fromUtc AND :toUtc AND milliliters = :milliliters
        AND paidMinor = :paidMinor AND currency = :currency""")
    suspend fun similar(vehicleId: Long, excludeId: Long, fromUtc: Long, toUtc: Long,
                        milliliters: Long, paidMinor: Long, currency: String): List<FuelEntry>

    @Insert
    suspend fun insert(entry: FuelEntry): Long

    @Update
    suspend fun update(entry: FuelEntry)

    @Query("DELETE FROM FuelEntry WHERE vehicleId = :vehicleId AND id = :id")
    suspend fun delete(vehicleId: Long, id: Long)

    @Query("UPDATE FuelEntry SET odometerMeters = :meters WHERE odometerReadingId = :readingId")
    suspend fun correctOdometer(readingId: Long, meters: Long)

    @Query("UPDATE FuelEntry SET odometerReadingId = NULL WHERE odometerReadingId = :readingId")
    suspend fun detachOdometer(readingId: Long)
}

internal sealed interface FuelAttachmentChange {
    data object Keep : FuelAttachmentChange
    data object Remove : FuelAttachmentChange
    data class Replace(val id: String) : FuelAttachmentChange
}

internal data class FuelDuplicate(val fuelId: Long, val sameImage: Boolean, val similarPurchase: Boolean)

internal class FuelDuplicateException(val matches: List<FuelDuplicate>) :
    IllegalArgumentException("Знайдено схожу заправку або той самий чек. Підтвердьте, якщо це інша покупка.")

internal class FuelRepository(private val db: TripDatabase, private val attachments: AttachmentStore? = null) {
    private val dao = db.fuel()
    private val attachmentDao = db.attachments()
    private val mileage = MileageRepository(db)

    fun entries(): Flow<List<FuelEntry>> = dao.entries(ACTIVE_VEHICLE_ID)

    /** Show potential duplicates; the save transaction repeats the check if a new receipt is attached. */
    suspend fun duplicates(entry: FuelEntry, attachmentId: String? = null): List<FuelDuplicate> = db.withTransaction {
        val hash = attachmentId?.let { attachmentDao.find(it)?.sha256 }
        duplicatesInTransaction(entry, hash)
    }

    private suspend fun duplicatesInTransaction(entry: FuelEntry, hash: String?): List<FuelDuplicate> {
        val window = 15 * 60_000L
        val start = maxOf(entry.measuredAtUtc, Long.MIN_VALUE + window) - window
        val end = minOf(entry.measuredAtUtc, Long.MAX_VALUE - window) + window
        val station = entry.station.trim().lowercase(Locale.ROOT)
        val similar = dao.similar(entry.vehicleId, entry.id, start, end, entry.milliliters, entry.paidMinor, entry.currency)
            .filter { it.station.trim().lowercase(Locale.ROOT) == station }.map { it.id }.toSet()
        val same = hash?.let { attachmentDao.fuelIdsForHash(it).toSet() }.orEmpty() - entry.id
        return (same + similar).sorted().map { FuelDuplicate(it, it in same, it in similar) }
    }

    /**
     * A confirmed odometer reading, purchase and new attachment owner are committed together.
     * Existing callers need not supply an attachment; Keep preserves the previously linked file.
     */
    suspend fun save(entry: FuelEntry, confirmOdometer: Boolean, expected: FuelEntry? = null,
                     attachment: FuelAttachmentChange = FuelAttachmentChange.Keep, allowDuplicate: Boolean = false): Long = db.profileWrites.write {
        val store = attachments
        if (store == null) {
            require(attachment == FuelAttachmentChange.Keep) { "Сховище вкладень недоступне." }
            return@write saveInTransaction(entry, confirmOdometer, expected, attachment, allowDuplicate).first
        }
        store.exclusive {
            val (id, removed) = saveInTransaction(entry, confirmOdometer, expected, attachment, allowDuplicate)
            removed?.let(store::removeFile)
            id
        }
    }

    private suspend fun saveInTransaction(entry: FuelEntry, confirmOdometer: Boolean, expected: FuelEntry?,
                                          attachment: FuelAttachmentChange, allowDuplicate: Boolean): Pair<Long, Attachment?> = db.withTransaction {
        require(entry.vehicleId == ACTIVE_VEHICLE_ID) { "Оберіть активне авто." }
        require(entry.id >= 0) { "Невірний запис заправки." }
        require(entry.measuredAtUtc <= System.currentTimeMillis()) { "Фактична заправка не може бути з майбутнього." }
        require(entry.station.isNotBlank()) { "Вкажіть АЗС." }
        require(entry.fuelType.isNotBlank()) { "Вкажіть тип пального." }
        require(entry.milliliters > 0) { "Кількість пального має бути додатною." }
        require(entry.nominalPriceMillis >= 0 && entry.paidMinor >= 0 && entry.discountMinor >= 0) {
            "Ціна, сплачена сума та знижка не можуть бути від’ємними."
        }
        Fuel.currencyScale(entry.currency)
        require(entry.odometerMeters == null || entry.odometerMeters >= 0) { "Одометр не може бути від’ємним." }
        require(!confirmOdometer || entry.odometerMeters != null) { "Вкажіть одометр для підтвердження." }

        val old = if (entry.id == 0L) null else requireNotNull(dao.find(ACTIVE_VEHICLE_ID, entry.id)) {
            "Заправка більше не існує."
        }
        require(expected == null || expected == old) {
            "Запис заправки змінився. Відкрийте його ще раз."
        }
        // A form opened before a change/deletion in the journal must not silently revive an
        // obsolete anchor. A caller should preserve the original reading ID when editing.
        require(entry.odometerReadingId == null || entry.odometerReadingId == old?.odometerReadingId) {
            "Пов’язаний показник змінився. Відкрийте запис заправки ще раз."
        }

        val pending = if (attachment is FuelAttachmentChange.Replace) {
            val row = requireNotNull(attachmentDao.find(attachment.id)) { "Вкладення недоступне." }
            requireNotNull(attachments).requireReceipt(row)
            if (!allowDuplicate) {
                val matches = duplicatesInTransaction(entry, row.sha256)
                if (matches.isNotEmpty()) throw FuelDuplicateException(matches)
            }
            row
        } else null

        val link = if (confirmOdometer) {
            mileage.saveInTransaction(entry.measuredAtUtc, requireNotNull(entry.odometerMeters))
        } else if (old != null && old.measuredAtUtc == entry.measuredAtUtc && old.odometerMeters == entry.odometerMeters) {
            // Changing only unrelated fields must not discard an already confirmed reading.
            old.odometerReadingId
        } else null
        val saved = entry.copy(station = entry.station.trim(), fuelType = entry.fuelType.trim(),
            odometerReadingId = link, comment = entry.comment.trim())
        val id = if (old == null) dao.insert(saved) else {
            dao.update(saved)
            old.id
        }

        var removed: Attachment? = null
        if (attachment != FuelAttachmentChange.Keep) {
            removed = attachmentDao.forFuel(id)
            if (removed != null) attachmentDao.deleteForFuel(id)
            if (pending != null) check(attachmentDao.attachFuel(pending.id, id) == 1) {
                "Вкладення вже використано."
            }
        }
        id to removed
    }

    /** Deleting a purchase deliberately leaves a separately confirmed odometer fact intact. */
    suspend fun delete(id: Long): Unit = db.profileWrites.write {
        val store = attachments
        if (store == null) db.withTransaction { dao.delete(ACTIVE_VEHICLE_ID, id) }
        else store.exclusive {
            val removed = db.withTransaction {
                if (dao.find(ACTIVE_VEHICLE_ID, id) == null) null else {
                    val linked = attachmentDao.forFuel(id)
                    dao.delete(ACTIVE_VEHICLE_ID, id) // Attachment link cascades; file deletion follows commit.
                    linked
                }
            }
            removed?.let(store::removeFile)
        }
    }
}
