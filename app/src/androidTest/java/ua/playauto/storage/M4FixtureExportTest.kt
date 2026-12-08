package ua.playauto

import androidx.room.RoomDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in generator for the next sprint, deliberately never opens the user's trips.db. */
@RunWith(AndroidJUnit4::class)
class M4FixtureExportTest {
    @Test fun exportM4(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("m4Fixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val assets = instrumentation.context.assets
        val export = File(context.noBackupFilesDir, "m4-export")
        val blobs = File(export, "attachments")
        val dbName = "m4-export.db"
        val source = context.getDatabasePath(dbName)
        check(!export.exists() && !source.exists()) { "Use a fresh isolated test profile for fixture export" }
        check(blobs.mkdirs())
        source.parentFile?.mkdirs()
        val oldBlob = "50c0608d-b3d1-4386-ba9e-cf01008a9384.blob"
        assets.open("fixtures/playauto-m3-room-v4.db").use { input -> source.outputStream().use { output -> input.copyTo(output) } }
        assets.open("fixtures/playauto-m3-attachments/$oldBlob").use { input -> File(blobs, oldBlob).outputStream().use { output -> input.copyTo(output) } }

        val db = TripDatabase.builder(context, dbName).setJournalMode(RoomDatabase.JournalMode.TRUNCATE).build()
        try {
            val store = AttachmentStore(db, context, blobs)
            val image = store.stage(ReceiptFixtureProvider.uri("valid.png"), allowDocuments = true)
            val pdf = store.stage(ReceiptFixtureProvider.uri("valid.pdf"), allowDocuments = true)
            val recordId = MaintenanceRepository(db, store).save(
                MaintenanceEntry(performedEpochDay = LocalDate.of(2026, 1, 15).toEpochDay(), odometerMeters = 100_040_000,
                    category = MaintenanceCategory.OIL_FILTERS, title = "Заміна мастила", laborMinor = 60_000,
                    currency = "UAH", station = "Синтетична СТО", comment = "M4 fixture"),
                listOf(MaintenancePart(name = "Мастило", manufacturer = "Synthetic A", costMinor = 123_456),
                    MaintenancePart(name = "Фільтр", manufacturer = "Synthetic B", costMinor = 23_456)),
                listOf(image.id, pdf.id))
            val record = requireNotNull(MaintenanceRepository(db, store).find(recordId))
            assertEquals(206_912L, record.entry.totalMinor)
            assertEquals(2, record.parts.size)
            assertEquals(setOf(image.id, pdf.id), record.attachments.map { it.id }.toSet())
            val reminders = ReminderRepository(db)
            reminders.save(ReminderPlan(title = "Заміна мастила", dueMeters = 105_040_000, intervalMeters = 5_000_000))
            reminders.save(ReminderPlan(title = "ГРМ", dueEpochDay = LocalDate.of(2027, 1, 15).toEpochDay(), intervalDays = 365))
            assertEquals(2, reminders.plans().first().size)
            assertEquals(2, store.forMaintenance(recordId).size)
            assertTrue(store.forFuel(3L)?.file?.exists() == true)
        } finally {
            db.close()
        }
        source.copyTo(File(export, "trips.db"))
        context.deleteDatabase(dbName)
    }
}
