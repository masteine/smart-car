package ua.playauto

import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.system.ErrnoException
import android.system.OsConstants
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.coroutines.coroutineContext

internal class InvalidProfileArchive(message: String, cause: Throwable) : IllegalArgumentException(message, cause)
internal class ProfileReplacementRequired : IllegalStateException("Потрібно підтвердити заміну й зберегти попередні дані.")

internal class RestorePreview(
    internal val source: Uri,
    internal val epoch: Long,
    internal val stage: File,
    internal val database: TripDatabase,
    internal val rows: List<Attachment>,
    internal val files: Map<String, File>,
    val reportingZone: String,
    val counts: Map<String, Long>,
    val replacesExisting: Boolean,
    val createdAtUtc: Long
) : Closeable {
    override fun close() {
        try { database.close() } finally { stage.deleteRecursively() }
    }
}

internal class ProfileData(
    private val context: Context,
    private val db: TripDatabase,
    private val attachments: AttachmentStore,
    private val pauseRecorder: suspend (suspend () -> Boolean) -> Boolean = { it() },
    private val afterRestore: () -> Unit = {},
    private val openInput: (Uri) -> InputStream = { uri ->
        context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
    },
    private val openOutput: (Uri) -> OutputStream = { uri ->
        context.contentResolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException()
    }
) {
    private fun stage(): File = Files.createTempDirectory(context.cacheDir.toPath(), TEMP_PREFIX).toFile()

    suspend fun export(uri: Uri, csv: Boolean) = withContext(Dispatchers.IO) {
        requireDocument(uri)
        val stage = stage()
        try {
            val document = File(stage, if (csv) "export.zip" else "export.json")
            attachments.exclusive {
                db.withTransaction {
                    val missing = db.attachments().all().filter {
                        val file = attachments.file(it)
                        !file.isFile || file.length() != it.byteCount
                    }.map { it.id }
                    ProfileExport.write(db.openHelper.writableDatabase, document, csv,
                        System.currentTimeMillis(), missing, coroutineContext)
                }
            }
            publish(document, uri)
        } finally { stage.deleteRecursively() }
    }

    suspend fun backup(uri: Uri) = withContext(Dispatchers.IO) {
        requireDocument(uri)
        val stage = stage()
        try {
            val document = File(stage, "backup.zip")
            whenIdle { writeBackup(stage, document) }
            publish(document, uri)
        } finally { stage.deleteRecursively() }
    }

    suspend fun inspect(uri: Uri): RestorePreview {
        requireDocument(uri)
        var stagedFiles: File? = null
        var stagedDb: TripDatabase? = null
        try {
            return withContext(Dispatchers.IO) {
                val stage = stage().also { stagedFiles = it }
                val payload = openInput(uri).let { stream ->
                    archiveValidation { ProfileArchive.read(stream, stage) }
                }
                val staged = TripDatabase.builder(context, File(stage, "profile.db").absolutePath)
                    .build().also { stagedDb = it }
                val (header, rows) = archiveValidation {
                    staged.withTransaction {
                        val parsed = ProfileRecords.import(staged.openHelper.writableDatabase, payload.records, coroutineContext)
                        parsed to staged.attachments().all()
                    }
                }
                archiveValidation {
                    require(rows.mapTo(hashSetOf()) { it.id } == payload.attachments.keys) {
                        "Архів не містить усіх вкладень із профілю."
                    }
                    for (row in rows) attachments.validateRestored(row, payload.attachments.getValue(row.id))
                }
                val (zone, counts) = staged.withTransaction {
                    val source = staged.openHelper.writableDatabase
                    ProfileRecords.zone(source) to ProfileRecords.counts(source)
                }
                val (epoch, populated) = db.profileWrites.exclusive {
                    db.profileWrites.epoch.value to db.withTransaction {
                        ProfileRecords.isPopulated(db.openHelper.writableDatabase)
                    }
                }
                RestorePreview(uri, epoch, stage, staged, rows, payload.attachments, zone, counts, populated, header.createdAtUtc)
            }
        } catch (error: Throwable) {
            withContext(Dispatchers.IO + NonCancellable) {
                try { stagedDb?.close() } finally { stagedFiles?.deleteRecursively() }
            }
            throw error
        }
    }

    suspend fun restore(preview: RestorePreview, previousBackup: Uri? = null) = withContext(Dispatchers.IO) {
        if (previousBackup != null) {
            requireDocument(previousBackup)
            require(previousBackup != preview.source) { "Виберіть окремий файл для попередньої копії." }
        }
        whenIdle {
            if (db.profileWrites.epoch.value != preview.epoch) throw ProfileChangedException()
            val populated = db.withTransaction { ProfileRecords.isPopulated(db.openHelper.writableDatabase) }
            if (previousBackup == null && (populated || preview.replacesExisting)) throw ProfileReplacementRequired()
            if (previousBackup != null) {
                val stage = stage()
                try {
                    val document = File(stage, "previous.zip")
                    writeBackup(stage, document)
                    publish(document, previousBackup)
                } finally { stage.deleteRecursively() }
            }
            val cancellation = coroutineContext
            try {
                attachments.installRestored(preview.rows, preview.files)
                cancellation.ensureActive()
                // Once Room commits, update observers and reconcile files even if the caller was canceled.
                withContext(NonCancellable) {
                    db.withTransaction {
                        val target = db.openHelper.writableDatabase
                        val source = preview.database.openHelper.readableDatabase
                        ProfileRecords.replace(target, source, cancellation)
                        target.execSQL("INSERT OR IGNORE INTO ProfileRevision (id, revision) VALUES (1, 0)")
                        target.execSQL("UPDATE ProfileRevision SET revision = revision + 1 WHERE id = 1")
                        cancellation.ensureActive()
                    }
                    db.profileWrites.restored()
                    try { afterRestore() } catch (_: RuntimeException) { }
                }
            } finally {
                // A failed commit keeps the old references. A successful commit keeps the new ones.
                // On process death the same reconciliation runs on the next launch.
                withContext(NonCancellable) {
                    try { attachments.cleanupLocked() } catch (_: Exception) { }
                }
            }
        }
    }

    private suspend fun whenIdle(block: suspend () -> Unit) {
        while (true) {
            coroutineContext.ensureActive()
            val complete = pauseRecorder {
                db.profileWrites.exclusive {
                    if (db.trips().active() != null) return@exclusive false
                    attachments.exclusive { block() }
                    true
                }
            }
            if (complete) return
            delay(250)
        }
    }

    private suspend fun writeBackup(stage: File, document: File) {
        val records = File(stage, "records.ndjson")
        val rows = db.withTransaction {
            ProfileRecords.write(db.openHelper.writableDatabase, records, System.currentTimeMillis(), coroutineContext)
            db.attachments().all()
        }
        val files = rows.associate { row ->
            val file = attachments.file(row)
            check(file.isFile && file.length() == row.byteCount && ProfileArchive.digest(file) == row.sha256) {
                "Вкладення пошкоджено або відсутнє."
            }
            row.id to file
        }
        ProfileArchive.write(document, records, files)
    }

    private suspend fun publish(file: File, uri: Uri) {
        var opened = false
        try {
            file.inputStream().use { input ->
                openOutput(uri).use { output ->
                    opened = true
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val length = input.read(buffer)
                        if (length < 0) break
                        output.write(buffer, 0, length)
                    }
                    output.flush()
                }
            }
        } catch (error: Throwable) {
            // ACTION_CREATE_DOCUMENT supplies a new file. A provider may report a late write error.
            if (opened) runCatching { openOutput(uri).close() }
            throw error
        }
    }

    private suspend fun <T> archiveValidation(block: suspend () -> T): T = try {
        block()
    } catch (error: Exception) {
        when {
            error is CancellationException || error is SecurityException || error is FileNotFoundException ||
                generateSequence<Throwable>(error) { it.cause }.any {
                    it is SQLiteFullException || it is ErrnoException && it.errno == OsConstants.ENOSPC
                } -> throw error
            else -> throw InvalidProfileArchive(
                error.message?.takeIf { it.any { c -> c in 'А'..'я' } }
                    ?: "Архів пошкоджений або має непідтримуваний формат.", error
            )
        }
    }

    private fun requireDocument(uri: Uri) {
        if (uri.scheme != "content") throw SecurityException("Виберіть файл через системний вибір документів.")
    }

    companion object {
        private const val TEMP_PREFIX = "playauto-profile-"

        fun cleanInterrupted(context: Context) {
            context.cacheDir.listFiles { file -> file.name.startsWith(TEMP_PREFIX) }.orEmpty().forEach {
                it.deleteRecursively()
            }
        }
    }
}
