package ua.playauto

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import java.util.UUID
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
class MaintenanceRepositoryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "m4-" + UUID.randomUUID() + ".db"
    private val directory = File(context.noBackupFilesDir, name + "-attachments")
    private var database: TripDatabase? = null

    @After fun cleanup() {
        database?.close()
        context.deleteDatabase(name)
        directory.deleteRecursively()
    }

    private fun open(): TripDatabase {
        database?.close()
        return TripDatabase.builder(context, name).build().also { database = it }
    }

    private fun store(db: TripDatabase) = AttachmentStore(db, context, directory)
    private fun entry() = MaintenanceEntry(performedEpochDay = LocalDate.of(2026, 1, 2).toEpochDay(),
        odometerMeters = 120_000_000, category = MaintenanceCategory.OIL_FILTERS, title = "Заміна мастила",
        laborMinor = 12999, currency = "UAH", station = "СТО", comment = "ТО-120")
    private val parts = listOf(MaintenancePart(name = "Мастило", manufacturer = "Manufacturer 1", costMinor = 170005),
        MaintenancePart(name = "Фільтр", manufacturer = "Manufacturer 2", costMinor = 28010))

    @Test fun exactPartsDocumentsAndCascadeSurviveRestart() = runBlocking {
        var db = open()
        var attachments = store(db)
        var repository = MaintenanceRepository(db, attachments)
        assertTrue(repository.entries().first().isEmpty())
        val odometer = MileageRepository(db)
        odometer.save(1_000, 100_000_000)
        val originalReadings = odometer.readings().first()
        val picture = attachments.stage(ReceiptFixtureProvider.uri("single-use.png").buildUpon()
            .appendQueryParameter("test", name).build(), allowDocuments = true)
        val pdf = attachments.stage(ReceiptFixtureProvider.uri("valid.pdf"), allowDocuments = true)
        assertEquals("application/pdf", pdf.mimeType)
        assertTrue(runCatching { attachments.stage(ReceiptFixtureProvider.uri("broken.pdf"), allowDocuments = true) }.isFailure)
        assertTrue(runCatching { attachments.stage(ReceiptFixtureProvider.uri("valid.pdf")) }.isFailure)
        assertEquals(setOf(picture.id, pdf.id), attachments.pendingMaintenance().map { it.id }.toSet())
        assertTrue(attachments.pending().isEmpty())
        assertNull(attachments.resume(picture.id))

        db = open()
        attachments = store(db)
        repository = MaintenanceRepository(db, attachments)
        assertEquals(pdf, attachments.resumeMaintenance(pdf.id))
        assertEquals(picture, attachments.resumeMaintenance(picture.id))
        val id = repository.save(entry().copy(totalMinor = 1), parts, listOf(picture.id, pdf.id))
        val saved = repository.entries().first().single()
        assertEquals(id, saved.entry.id)
        assertEquals(211014L, saved.entry.totalMinor)
        assertEquals(parts.map { it.manufacturer }, saved.parts.map { it.manufacturer })
        assertEquals(setOf(picture.id, pdf.id), saved.attachments.map { it.id }.toSet())
        assertTrue(attachments.pendingMaintenance().isEmpty())
        assertNull(attachments.resumeMaintenance(pdf.id))
        attachments.cancelMaintenance(pdf.id)
        assertTrue(pdf.file.exists()) // A stale draft cancel cannot destroy a committed document.
        assertEquals(originalReadings, MileageRepository(db).readings().first())

        db = open()
        attachments = store(db)
        repository = MaintenanceRepository(db, attachments)
        assertEquals(saved, repository.find(id))
        val committed = attachments.forMaintenance(id).associateBy { it.id }
        assertEquals(pdf.sha256, committed.getValue(pdf.id).sha256)
        assertEquals(picture.sha256, committed.getValue(picture.id).sha256)
        val preview = MaintenancePdf.render(context, committed.getValue(pdf.id).file, page = 1)
        assertEquals(2, preview.pageCount)
        assertTrue(preview.bitmap.width in 1..1200 && preview.bitmap.height in 1..1200)
        preview.bitmap.recycle()
        val photo = BitmapFactory.decodeFile(committed.getValue(picture.id).file.absolutePath)
        assertEquals(64, photo.width)
        photo.recycle()

        repository.save(saved.entry, listOf(saved.parts.first().copy(costMinor = 190005), saved.parts.last()),
            listOf(pdf.id), expected = saved)
        assertEquals(231014L, repository.find(id)?.entry?.totalMinor)
        assertEquals(1, attachments.forMaintenance(id).size)
        assertFalse(picture.file.exists())
        assertTrue(pdf.file.exists())
        assertTrue(runCatching { repository.save(saved.entry, parts, listOf(pdf.id), expected = saved) }.isFailure)
        repository.delete(id)
        assertTrue(repository.entries().first().isEmpty())
        assertTrue(attachments.forMaintenance(id).isEmpty())
        assertFalse(pdf.file.exists())
        assertEquals(0, db.openHelper.readableDatabase.query("SELECT * FROM MaintenancePart").use { it.count })
        assertEquals(0, db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count })
        assertEquals(originalReadings, MileageRepository(db).readings().first())
    }

    @Test fun workflowsAreIsolatedAndRollbackRetainsPreviousFilesAndParts() = runBlocking {
        val db = open()
        val attachments = store(db)
        val repository = MaintenanceRepository(db, attachments)
        val fuel = FuelRepository(db, attachments)
        val receipt = attachments.stage(ReceiptFixtureProvider.uri("valid.png"))
        val document = attachments.stage(ReceiptFixtureProvider.uri("different.png"), allowDocuments = true)

        attachments.cancel(document.id)
        attachments.cancelMaintenance(receipt.id)
        assertEquals(receipt, attachments.resume(receipt.id))
        assertEquals(document, attachments.resumeMaintenance(document.id))
        assertNull(attachments.resumeMaintenance(receipt.id))
        assertTrue(runCatching { repository.save(entry(), parts, listOf(receipt.id)) }.isFailure)
        val purchase = FuelEntry(measuredAtUtc = 1000L, station = "OKKO", fuelType = "А-95", milliliters = 20_000,
            nominalPriceMillis = 80_000, paidMinor = 160_000, currency = "UAH")
        assertTrue(runCatching {
            fuel.save(purchase, false, attachment = FuelAttachmentChange.Replace(document.id))
        }.isFailure)
        val fuelId = fuel.save(purchase, false, attachment = FuelAttachmentChange.Replace(receipt.id))
        val maintenanceId = repository.save(entry(), parts, listOf(document.id))
        val saved = requireNotNull(repository.find(maintenanceId))
        assertTrue(runCatching { repository.save(entry(), parts, listOf(document.id)) }.isFailure)
        val sqlite = db.openHelper.writableDatabase
        // Test both directions; the second is independent of the unique fuel-owner index.
        assertTrue(runCatching {
            sqlite.execSQL("UPDATE Attachment SET fuelEntryId = ? WHERE id = ?", arrayOf(fuelId, document.id))
        }.isFailure)
        assertTrue(runCatching {
            sqlite.execSQL("UPDATE Attachment SET maintenanceEntryId = ? WHERE id = ?", arrayOf(maintenanceId, receipt.id))
        }.isFailure)

        val replacement = attachments.stage(ReceiptFixtureProvider.uri("valid.png"), allowDocuments = true)
        sqlite.execSQL("""CREATE TRIGGER fail_m4_attachment BEFORE UPDATE ON Attachment
            WHEN NEW.maintenanceEntryId IS NOT NULL BEGIN SELECT RAISE(ABORT, 'forced failure'); END""")
        try {
            assertTrue(runCatching {
                repository.save(saved.entry.copy(laborMinor = 1), listOf(parts.last()),
                    listOf(replacement.id), expected = saved)
            }.isFailure)
            assertEquals(saved, repository.find(maintenanceId))
            assertTrue(document.file.exists())
            assertEquals(replacement, attachments.resumeMaintenance(replacement.id))
        } finally {
            sqlite.execSQL("DROP TRIGGER fail_m4_attachment")
        }
        assertTrue(runCatching { repository.save(saved.entry.copy(laborMinor = Long.MAX_VALUE), parts, listOf(document.id)) }.isFailure)
        assertEquals(saved, repository.find(maintenanceId))
        repository.delete(maintenanceId)
        attachments.cancelMaintenance(replacement.id)
        assertFalse(replacement.file.exists())
        assertEquals(receipt, attachments.forFuel(fuelId))
        assertTrue(receipt.file.exists())
        assertEquals(1, fuel.entries().first().size)
    }

    @Test fun physicalV4MigratesPriorRowsAndPrivateReceipt() = runBlocking {
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        fun copy(asset: String, target: File) = instrumentation.context.assets.open(asset).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        copy("fixtures/playauto-m3-room-v4.db", file)
        directory.mkdirs()
        val uuid = "50c0608d-b3d1-4386-ba9e-cf01008a9384"
        val blob = uuid + ".blob"
        copy("fixtures/playauto-m3-attachments/" + blob, File(directory, blob))
        val queries = listOf("SELECT * FROM Vehicle ORDER BY id", "SELECT * FROM OdometerReading ORDER BY id",
            "SELECT * FROM Trip ORDER BY id", "SELECT * FROM Sample ORDER BY tripId, sequence",
            "SELECT * FROM TripEvent ORDER BY id", "SELECT * FROM FuelEntry ORDER BY id",
            "SELECT id, sha256, mimeType, byteCount, width, height, createdAtUtc, fuelEntryId FROM Attachment ORDER BY id",
            "SELECT * FROM sqlite_sequence ORDER BY name")
        val prior = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { old ->
            assertEquals(4, old.version)
            queries.map { old.rawQuery(it, null).values() }
        }
        val db = open()
        val sqlite = db.openHelper.readableDatabase
        assertEquals(7, sqlite.version)
        assertEquals(prior, queries.map { sqlite.query(it).values() })
        assertEquals(listOf(listOf("fuel", null)), sqlite.query("SELECT draftKind, maintenanceEntryId FROM Attachment").values())
        assertTrue(MaintenanceRepository(db, store(db)).entries().first().isEmpty())
        val attachment = requireNotNull(store(db).forFuel(3L))
        assertEquals(uuid, attachment.id)
        assertEquals("742a351e535434cb5ddd270f4f6251647142773bc69594f179b6a415fd361f64", attachment.sha256)
        assertNotNull(BitmapFactory.decodeFile(attachment.file.absolutePath).also { it?.recycle() })
        assertEquals(0, sqlite.query("PRAGMA foreign_key_check").use { it.count })
        assertEquals(listOf(listOf("ok")), sqlite.query("PRAGMA integrity_check").values())
    }

    private fun Cursor.values(): List<List<String?>> = use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
        }
    }
}
