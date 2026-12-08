package ua.playauto

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentStoreTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val token = UUID.randomUUID().toString()
    private val name = "m3-$token.db"
    private val folder = File(context.noBackupFilesDir, "m3-test-$token")
    private var database: TripDatabase? = null

    @After fun cleanup() {
        database?.close()
        context.deleteDatabase(name)
        folder.deleteRecursively()
    }

    private fun open(): TripDatabase = TripDatabase.builder(context, name).build().also { database = it }
    private fun reopen(): TripDatabase {
        database?.close()
        return open()
    }
    private fun store(db: TripDatabase) = AttachmentStore(db, context, folder)
    private fun uri(name: String = "valid.png") = ReceiptFixtureProvider.uri(name)
    private fun entry(at: Long = 1000L) = FuelEntry(measuredAtUtc = at, station = "OKKO", fuelType = "А-95",
        milliliters = 20_500, nominalPriceMillis = 80_000, paidMinor = 160_000, discountMinor = 4_000,
        currency = "UAH", odometerMeters = 100_000)

    @Test fun draftSurvivesReopeningAndCommitRetainsSamePrivateImage() = runBlocking {
        var db = open()
        var attachments = store(db)
        val source = uri("single-use.png").buildUpon().appendQueryParameter("test", token).build()
        val pending = attachments.stage(source)
        assertTrue(runCatching { context.contentResolver.openInputStream(source)?.close() }.isFailure)
        assertEquals("image/png", pending.mimeType)
        assertEquals(64, pending.width)
        assertEquals(32, pending.height)
        assertEquals(pending.file.length(), pending.byteCount)
        assertEquals(64, pending.sha256.length)
        assertTrue(pending.file.canonicalPath.startsWith(folder.canonicalPath + File.separator))
        assertEquals(listOf(pending.id), attachments.pending().map { it.id })
        assertTrue(FuelRepository(db, attachments).entries().first().isEmpty())

        // Lost/unreferenced temp and final files are recovered without deleting a valid draft.
        val partial = File(folder, UUID.randomUUID().toString() + ".part").apply { writeText("partial") }
        val orphan = File(folder, UUID.randomUUID().toString() + ".blob").apply { writeText("orphan") }
        db = reopen()
        attachments = store(db)
        attachments.cleanup()
        assertFalse(partial.exists())
        assertFalse(orphan.exists())
        assertEquals(pending, attachments.resume(pending.id))
        val fuel = FuelRepository(db, attachments)
        val id = fuel.save(entry(), true, attachment = FuelAttachmentChange.Replace(pending.id))
        assertNull(attachments.resume(pending.id))
        assertTrue(attachments.pending().isEmpty())
        assertEquals(pending, attachments.forFuel(id))
        assertEquals(1, MileageRepository(db).readings().first().size)

        // Reopen again; the storage object is independent of the original external content URI.
        db = reopen()
        attachments = store(db)
        val committed = requireNotNull(attachments.forFuel(id))
        val digest = MessageDigest.getInstance("SHA-256").digest(committed.file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(pending.sha256, digest)
        val bitmap = BitmapFactory.decodeFile(committed.file.absolutePath)
        assertNotNull(bitmap)
        assertEquals(64, bitmap.width)
        bitmap.recycle()
        val saved = FuelRepository(db, attachments).entries().first().single()
        assertEquals(id, saved.id)
        assertNotNull(saved.odometerReadingId)
        FuelRepository(db, attachments).save(saved.copy(comment = "edited"), false, expected = saved)
        assertEquals(pending, attachments.forFuel(id))
        FuelRepository(db, attachments).delete(id)
        assertNull(attachments.forFuel(id))
        assertFalse(pending.file.exists())
        assertEquals(1, MileageRepository(db).readings().first().size)
    }

    @Test fun invalidSourcesAndCancelledDraftsNeverLeaveFilesOrRows() = runBlocking {
        val db = open()
        val attachments = store(db)
        val invalid = listOf(uri("oversized.png"), uri("wrong-mime.png"), uri("text.png"),
            uri("large.png"), uri("empty.png"), uri("bad.png"), uri("missing.png"),
            Uri.parse("content://ua.playauto.invalid/no-access"),
            Uri.parse("content://ua.playauto.debug.test.m3-restricted/valid.png"),
            Uri.fromFile(File(context.filesDir, "secret")))
        for (source in invalid) {
            assertTrue("Should reject $source", runCatching { attachments.stage(source) }.isFailure)
            assertTrue("Should clean $source", folder.listFiles().orEmpty().isEmpty())
            assertTrue(attachments.pending().isEmpty())
        }
        val pending = attachments.stage(uri())
        attachments.cancel(pending.id)
        attachments.cancel(pending.id)
        assertNull(attachments.resume(pending.id))
        assertFalse(pending.file.exists())
        assertTrue(db.attachments().ids().isEmpty())
    }

    @Test fun duplicateWarningAndRollbackAreAtomicWithReceiptAndOdometer() = runBlocking {
        val db = open()
        val attachments = store(db)
        val fuel = FuelRepository(db, attachments)
        val first = attachments.stage(uri())
        val duplicate = attachments.stage(uri())
        val different = attachments.stage(uri("different.png"))
        assertEquals(first.sha256, duplicate.sha256)
        assertTrue(first.sha256 != different.sha256)
        val id = fuel.save(entry(), true, attachment = FuelAttachmentChange.Replace(first.id))
        assertEquals(listOf(FuelDuplicate(id, sameImage = true, similarPurchase = true)), fuel.duplicates(entry(), duplicate.id))
        assertEquals(listOf(FuelDuplicate(id, sameImage = true, similarPurchase = false)),
            fuel.duplicates(entry().copy(station = "WOG"), duplicate.id))
        assertEquals(listOf(FuelDuplicate(id, sameImage = false, similarPurchase = true)), fuel.duplicates(entry(), different.id))
        val rejected = runCatching {
            fuel.save(entry(), true, attachment = FuelAttachmentChange.Replace(duplicate.id))
        }.exceptionOrNull()
        assertTrue(rejected is FuelDuplicateException)
        assertEquals(1, fuel.entries().first().size)
        assertEquals(duplicate, attachments.resume(duplicate.id))
        val confirmed = fuel.save(entry(), true, attachment = FuelAttachmentChange.Replace(duplicate.id), allowDuplicate = true)
        assertEquals(2, fuel.entries().first().size)
        assertEquals(1, MileageRepository(db).readings().first().size)

        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("""CREATE TRIGGER fail_m3_attachment BEFORE UPDATE ON Attachment
            WHEN NEW.fuelEntryId IS NOT NULL BEGIN SELECT RAISE(ABORT, 'forced failure'); END""")
        try {
            assertTrue(runCatching {
                fuel.save(entry(2_000_000L).copy(odometerMeters = 200_000L), true,
                    attachment = FuelAttachmentChange.Replace(different.id))
            }.isFailure)
            assertEquals(2, fuel.entries().first().size)
            assertEquals(1, MileageRepository(db).readings().first().size)
            assertEquals(different, attachments.resume(different.id))
            val old = fuel.entries().first().single { it.id == id }
            assertTrue(runCatching {
                fuel.save(old.copy(comment = "should roll back"), false, expected = old,
                    attachment = FuelAttachmentChange.Replace(different.id), allowDuplicate = true)
            }.isFailure)
            assertEquals(old, fuel.entries().first().single { it.id == id })
            assertEquals(first, attachments.forFuel(id))
            assertTrue(first.file.exists())
            assertTrue(different.file.exists())
        } finally {
            sqlite.execSQL("DROP TRIGGER fail_m3_attachment")
        }
        val old = fuel.entries().first().single { it.id == id }
        fuel.save(old, false, expected = old, attachment = FuelAttachmentChange.Replace(different.id), allowDuplicate = true)
        assertFalse(first.file.exists())
        assertEquals(different, attachments.forFuel(id))
        fuel.save(old, false, expected = old, attachment = FuelAttachmentChange.Remove)
        assertNull(attachments.forFuel(id))
        assertFalse(different.file.exists())
        assertEquals(duplicate, attachments.forFuel(confirmed))
        // A stale cancel cannot delete a now-owned file.
        attachments.cancel(duplicate.id)
        assertTrue(duplicate.file.exists())
        assertTrue(sqlite.query("PRAGMA foreign_key_check").use { it.count == 0 })
    }

    @Test fun concurrentSameImageOnlyCommitsOnceWithoutExplicitOverride() = runBlocking {
        val db = open()
        val attachments = store(db)
        val fuel = FuelRepository(db, attachments)
        val first = attachments.stage(uri())
        val second = attachments.stage(uri())
        val results = coroutineScope {
            listOf(first, second).map { draft -> async(Dispatchers.Default) {
                runCatching { fuel.save(entry(), true, attachment = FuelAttachmentChange.Replace(draft.id)) }
            } }.awaitAll()
        }
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, results.count { it.exceptionOrNull() is FuelDuplicateException })
        assertEquals(1, fuel.entries().first().size)
        assertEquals(1, attachments.pending().size)
        assertEquals(1, MileageRepository(db).readings().first().size)
    }

    @Test fun physicalV3MigratesAllPriorRowsAndSequencesExactly() = runBlocking {
        val file = context.getDatabasePath(name).also { target ->
            target.parentFile?.mkdirs()
            instrumentation.context.assets.open("fixtures/playauto-m2-room-v3.db").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val queries = listOf("SELECT * FROM Vehicle ORDER BY id", "SELECT * FROM OdometerReading ORDER BY id",
            "SELECT * FROM Trip ORDER BY id", "SELECT * FROM Sample ORDER BY tripId, sequence",
            "SELECT * FROM TripEvent ORDER BY id", "SELECT * FROM FuelEntry ORDER BY id",
            "SELECT * FROM sqlite_sequence ORDER BY name")
        val prior = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { old ->
            assertEquals(3, old.version)
            queries.map { old.rawQuery(it, null).values() }
        }
        val db = open()
        val sqlite = db.openHelper.readableDatabase
        assertEquals(7, sqlite.version)
        assertEquals(prior, queries.map { sqlite.query(it).values() })
        assertTrue(db.attachments().ids().isEmpty())
        assertTrue(sqlite.query("PRAGMA foreign_key_check").values().isEmpty())
        assertEquals(listOf(listOf("ok")), sqlite.query("PRAGMA integrity_check").values())
        val attachments = store(db)
        val existing = FuelRepository(db, attachments).entries().first().first()
        val pending = attachments.stage(uri())
        FuelRepository(db, attachments).save(existing, false, expected = existing,
            attachment = FuelAttachmentChange.Replace(pending.id), allowDuplicate = true)
        assertEquals(prior, queries.map { sqlite.query(it).values() })
        val reopened = reopen()
        assertEquals(pending.sha256, store(reopened).forFuel(existing.id)?.sha256)
    }

    private fun Cursor.values(): List<List<Any?>> = use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { column ->
                when (cursor.getType(column)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(column)
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(column)
                    Cursor.FIELD_TYPE_STRING -> cursor.getString(column)
                    else -> error("Unexpected column type")
                }
            })
        }
    }
}
