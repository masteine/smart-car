package ua.playauto

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * A null owner signifies a durable, unconfirmed import. draftKind distinguishes which
 * workflow owns pending files, including images usable by both workflows.
 * No URI, external file name or absolute path is persisted.
 */
@Entity(
    indices = [Index(value = ["fuelEntryId"], unique = true), Index("sha256"), Index("maintenanceEntryId")],
    foreignKeys = [
        ForeignKey(entity = FuelEntry::class, parentColumns = ["id"],
            childColumns = ["fuelEntryId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = MaintenanceEntry::class, parentColumns = ["id"],
            childColumns = ["maintenanceEntryId"], onDelete = ForeignKey.CASCADE)
    ]
)
internal data class Attachment(
    @PrimaryKey val id: String,
    val sha256: String,
    val mimeType: String,
    val byteCount: Long,
    val width: Int?,
    val height: Int?,
    val createdAtUtc: Long,
    val fuelEntryId: Long? = null,
    val maintenanceEntryId: Long? = null,
    @ColumnInfo(defaultValue = "'fuel'") val draftKind: String = "fuel"
)

@Dao
internal interface AttachmentDao {
    @Insert
    suspend fun insert(row: Attachment)

    @Query("SELECT * FROM Attachment WHERE id = :id")
    suspend fun find(id: String): Attachment?

    @Query("""SELECT * FROM Attachment WHERE fuelEntryId IS NULL AND maintenanceEntryId IS NULL
        AND draftKind = :kind ORDER BY createdAtUtc DESC, id DESC""")
    suspend fun pending(kind: String): List<Attachment>

    @Query("SELECT * FROM Attachment WHERE fuelEntryId = :fuelId")
    suspend fun forFuel(fuelId: Long): Attachment?

    @Query("SELECT * FROM Attachment WHERE maintenanceEntryId = :entryId ORDER BY id")
    suspend fun forMaintenance(entryId: Long): List<Attachment>

    @Query("SELECT fuelEntryId FROM Attachment WHERE sha256 = :hash AND fuelEntryId IS NOT NULL")
    suspend fun fuelIdsForHash(hash: String): List<Long>

    @Query("SELECT * FROM Attachment")
    suspend fun all(): List<Attachment>

    @Query("SELECT id FROM Attachment")
    suspend fun ids(): List<String>

    @Query("""UPDATE Attachment SET fuelEntryId = :fuelId WHERE id = :id AND
        fuelEntryId IS NULL AND maintenanceEntryId IS NULL AND draftKind = 'fuel'""")
    suspend fun attachFuel(id: String, fuelId: Long): Int

    @Query("""UPDATE Attachment SET maintenanceEntryId = :entryId WHERE id = :id AND
        fuelEntryId IS NULL AND maintenanceEntryId IS NULL AND draftKind = 'maintenance'""")
    suspend fun attachMaintenance(id: String, entryId: Long): Int

    @Query("""DELETE FROM Attachment WHERE id = :id AND fuelEntryId IS NULL
        AND maintenanceEntryId IS NULL AND draftKind = :kind""")
    suspend fun cancel(id: String, kind: String): Int

    @Query("DELETE FROM Attachment WHERE fuelEntryId = :fuelId")
    suspend fun deleteForFuel(fuelId: Long)

    @Query("DELETE FROM Attachment WHERE id = :id AND maintenanceEntryId = :entryId")
    suspend fun deleteForMaintenance(id: String, entryId: Long)
}

internal data class AttachmentDraft(
    val id: String,
    val file: File,
    val sha256: String,
    val mimeType: String,
    val byteCount: Long,
    val width: Int?,
    val height: Int?
)

internal class AttachmentStore(
    private val db: TripDatabase,
    context: Context,
    private val directory: File = File(context.noBackupFilesDir, "attachments")
) {
    private val appContext = context.applicationContext
    private val resolver = context.applicationContext.contentResolver
    private val dao = db.attachments()
    private val serial = Mutex()

    /** Serialize file publication and orphan collection, including calls from fuel transactions. */
    internal suspend fun <T> exclusive(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        serial.withLock { block() }
    }

    internal suspend fun <T> mutate(block: suspend () -> T): T = db.profileWrites.write { exclusive(block) }

    private fun validId(id: String): Boolean = runCatching {
        UUID.fromString(id).toString() == id
    }.getOrDefault(false)

    private fun legacyFile(id: String): File {
        require(validId(id)) { "Некоректний ідентифікатор вкладення." }
        return File(directory, "$id.blob")
    }

    private fun restoredFile(row: Attachment): File {
        require(validId(row.id) && hashPattern.matches(row.sha256))
        return File(directory, "${row.id}-${row.sha256}.blob")
    }

    internal fun file(row: Attachment): File = restoredFile(row).takeIf { it.isFile } ?: legacyFile(row.id)

    private fun draft(row: Attachment): AttachmentDraft? {
        val source = file(row)
        if (!source.isFile || source.length() != row.byteCount) return null
        return AttachmentDraft(row.id, source, row.sha256, row.mimeType, row.byteCount, row.width, row.height)
    }

    /**
     * Import only a granted content URI, while its temporary permission is still valid.
     * Copy to a bounded partial file, inspect the actual bytes, then publish the private file
     * before inserting its pending row. A crash between the two leaves an orphan, never a
     * database reference to an unfinished file.
     */
    suspend fun stage(uri: Uri, allowDocuments: Boolean = false): AttachmentDraft = mutate {
        require(uri.scheme == "content") { "Виберіть файл через системний вибір або меню «Поділитися»." }
        val declared = resolver.getType(uri)?.lowercase(Locale.ROOT)
        if (declared != null && declared != "application/octet-stream") {
            val extra = if (allowDocuments) " та PDF" else ""
            require(declared in imageTypes || allowDocuments && declared == "application/pdf") {
                "Підтримуються зображення JPEG, PNG, WebP$extra."
            }
        }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Не вдалося підготувати сховище.")
        val id = UUID.randomUUID().toString()
        val partial = File(directory, "$id.part")
        val destination = legacyFile(id)
        val hash = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            val stream = resolver.openInputStream(uri) ?: throw IOException("Файл недоступний.")
            stream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        require(size <= MAX_BYTES) { "Вкладення перевищує 20 МіБ." }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            require(size > 0) { "Файл порожній." }
            val metadata = inspect(partial, allowDocuments)
            require(declared == null || declared == "application/octet-stream" || declared == metadata.mimeType) {
                "Тип файлу не відповідає його вмісту."
            }
            if (!partial.renameTo(destination)) throw IOException("Не вдалося зберегти вкладення.")
            val row = Attachment(id, hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) },
                metadata.mimeType, size, metadata.width, metadata.height, System.currentTimeMillis(),
                draftKind = if (allowDocuments) "maintenance" else "fuel")
            // After a successful rename never delete the destination on coroutine cancellation:
            // the insert may already have committed. Only the orphan collector decides ownership.
            dao.insert(row)
            checkNotNull(draft(row))
        } finally {
            partial.delete()
        }
    }

    private suspend fun resume(id: String, kind: String): AttachmentDraft? = exclusive {
        if (!validId(id)) null else dao.find(id)?.takeIf {
            it.fuelEntryId == null && it.maintenanceEntryId == null && it.draftKind == kind
        }?.let(::draft)
    }

    suspend fun resume(id: String): AttachmentDraft? = resume(id, "fuel")
    suspend fun resumeMaintenance(id: String): AttachmentDraft? = resume(id, "maintenance")

    suspend fun pending(): List<AttachmentDraft> = exclusive { dao.pending("fuel").mapNotNull(::draft) }
    suspend fun pendingMaintenance(): List<AttachmentDraft> = exclusive { dao.pending("maintenance").mapNotNull(::draft) }

    suspend fun forFuel(id: Long): AttachmentDraft? = exclusive { dao.forFuel(id)?.let(::draft) }
    suspend fun forMaintenance(id: Long): List<AttachmentDraft> = exclusive { dao.forMaintenance(id).mapNotNull(::draft) }
    suspend fun preview(id: String): AttachmentDraft? = exclusive {
        if (!validId(id)) null else dao.find(id)?.let(::draft)
    }

    private suspend fun cancel(id: String, kind: String): Unit = mutate {
        val row = if (validId(id)) dao.find(id) else null
        if (row != null && dao.cancel(id, kind) != 0) removeFile(row)
    }

    suspend fun cancel(id: String): Unit = cancel(id, "fuel")
    suspend fun cancelMaintenance(id: String): Unit = cancel(id, "maintenance")

    internal fun requireReceipt(row: Attachment) {
        require(row.fuelEntryId == null && row.maintenanceEntryId == null && row.draftKind == "fuel" &&
            row.mimeType in imageTypes && draft(row) != null) {
            "Вкладення недоступне. Виберіть зображення ще раз."
        }
    }

    internal fun requireMaintenance(row: Attachment, entryId: Long?) {
        require(row.fuelEntryId == null && (row.maintenanceEntryId == null || row.maintenanceEntryId == entryId) &&
            row.draftKind == "maintenance" && (row.mimeType in imageTypes || row.mimeType == "application/pdf") &&
            draft(row) != null) {
            "Вкладення недоступне. Виберіть файл ще раз."
        }
    }

    internal fun removeFile(row: Attachment) {
        if (!canRemoveFiles()) return
        restoredFile(row).delete()
        legacyFile(row.id).delete()
    }

    internal suspend fun validateRestored(row: Attachment, source: File) {
        require(source.length() == row.byteCount && ProfileArchive.digest(source) == row.sha256) {
            "Вміст вкладення не відповідає запису."
        }
        val metadata = inspect(source, allowDocuments = row.draftKind == "maintenance")
        require(metadata.mimeType == row.mimeType && metadata.width == row.width && metadata.height == row.height) {
            "Тип або розміри вкладення не відповідають запису."
        }
    }

    /** Install immutable candidates. Existing rows continue resolving their original bytes until commit. */
    internal suspend fun installRestored(rows: List<Attachment>, files: Map<String, File>) {
        if (rows.isEmpty()) return
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Не вдалося підготувати сховище.")
        for (row in rows) {
            coroutineContext.ensureActive()
            val existing = file(row)
            if (existing.isFile && existing.length() == row.byteCount && ProfileArchive.digest(existing) == row.sha256) continue
            val destination = restoredFile(row)
            val partial = File.createTempFile("restore-", ".part", directory)
            try {
                files.getValue(row.id).inputStream().use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                        output.fd.sync()
                    }
                }
                Os.rename(partial.path, destination.path)
            } finally {
                partial.delete()
            }
        }
        // SQLite can only commit references after directory entries are durable.
        for (folder in listOf(directory, directory.parentFile!!)) {
            val fd = Os.open(folder.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
        }
    }

    /**
     * Pending rows survive process death without a time limit. Garbage collection removes
     * unreferenced files and interrupted copies, never a committed or pending file.
     */
    suspend fun cleanup() = mutate { cleanupLocked() }

    internal suspend fun cleanupLocked() {
        if (!canRemoveFiles()) return
        val known = dao.all().mapTo(hashSetOf()) { file(it).name }
        for (candidate in directory.listFiles().orEmpty()) {
            val id = candidate.nameWithoutExtension
            val attachment = validId(id) || (id.length == 101 && validId(id.take(36)) &&
                id[36] == '-' && hashPattern.matches(id.substring(37)))
            if (candidate.extension == "part" && (attachment || id.startsWith("restore-")) ||
                candidate.extension == "blob" && attachment && candidate.name !in known) candidate.delete()
        }
    }

    // A busy WAL checkpoint leaves the old file available until another cleanup succeeds.
    private fun canRemoveFiles(): Boolean = try {
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() && it.getInt(0) == 0 }
    } catch (_: android.database.sqlite.SQLiteException) { false }

    private data class Metadata(val mimeType: String, val width: Int?, val height: Int?)

    private suspend fun inspect(source: File, allowDocuments: Boolean): Metadata {
        val header = ByteArray(12)
        val read = source.inputStream().use { it.read(header) }
        fun ascii(start: Int, text: String) = read >= start + text.length &&
            header.copyOfRange(start, start + text.length).contentEquals(text.toByteArray(Charsets.US_ASCII))
        val extra = if (allowDocuments) " або PDF" else ""
        val mime = when {
            read >= 8 && header.copyOf(8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)) -> "image/png"
            read >= 3 && header[0] == (-1).toByte() && header[1] == (-40).toByte() && header[2] == (-1).toByte() -> "image/jpeg"
            ascii(0, "RIFF") && ascii(8, "WEBP") -> "image/webp"
            allowDocuments && ascii(0, "%PDF-") -> "application/pdf"
            else -> throw IllegalArgumentException("Файл не є підтримуваним зображенням$extra.")
        }
        if (mime == "application/pdf") {
            // Reject malformed envelopes before handing the bytes to the isolated renderer.
            RandomAccessFile(source, "r").use { input ->
                val length = minOf(input.length(), 1024).toInt()
                val tail = ByteArray(length)
                input.seek(input.length() - length)
                input.readFully(tail)
                require(tail.toString(Charsets.US_ASCII).trimEnd().endsWith("%%EOF")) { "PDF пошкоджено." }
            }
            MaintenancePdf.validate(appContext, source)
            return Metadata(mime, null, null)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        require(bounds.outMimeType == mime && width in 1..MAX_EDGE && height in 1..MAX_EDGE &&
            width.toLong() * height <= MAX_PIXELS) { "Зображення пошкоджене або перевищує допустимі розміри (8192 пікселів, 24 Мп)." }
        // Decode only a small sample; the original bytes are retained for preview and OCR.
        var sample = 1
        while (maxOf(width, height) / sample > 1024) sample *= 2
        val bitmap = BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        requireNotNull(bitmap) { "Не вдалося прочитати зображення." }.recycle()
        return Metadata(mime, width, height)
    }

    companion object {
        const val MAX_BYTES = 20L * 1024 * 1024
        const val MAX_EDGE = 8192
        const val MAX_PIXELS = 24_000_000L
        private val imageTypes = setOf("image/jpeg", "image/png", "image/webp")
        private val hashPattern = Regex("[a-f0-9]{64}")
    }
}
