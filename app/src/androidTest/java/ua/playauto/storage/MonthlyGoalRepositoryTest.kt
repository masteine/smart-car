package ua.playauto

import android.content.res.AssetManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.time.YearMonth
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MonthlyGoalRepositoryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "m6-goals-${UUID.randomUUID()}.db"
    private val blobs = File(context.cacheDir, name)
    private var database: TripDatabase? = null

    private fun open() = TripDatabase.builder(context, name).build().also { database = it }

    @After fun cleanup() {
        database?.close()
        context.deleteDatabase(name)
        blobs.deleteRecursively()
    }

    @Test fun physicalV5PreservesRowsTriggersAndPrivateAttachments() = runBlocking {
        val file = context.getDatabasePath(name)
        instrumentation.context.assets.copyMonthlyGoalSource(file, blobs)
        val tables = listOf("Attachment", "FuelEntry", "MaintenanceEntry", "MaintenancePart", "OdometerReading",
            "ReminderPlan", "Sample", "Trip", "TripEvent", "Vehicle", "sqlite_sequence")
        val queries = tables.map { "SELECT * FROM $it ORDER BY rowid" } +
            "SELECT name, sql FROM sqlite_master WHERE type = 'trigger' ORDER BY name"
        val before = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { old ->
            assertEquals(5, old.version)
            queries.map { old.rawQuery(it, null).values() }
        }
        val db = open()
        val sqlite = db.openHelper.writableDatabase
        assertEquals(7, sqlite.version)
        for ((index, query) in queries.withIndex()) assertEquals(query, before[index], sqlite.query(query).values())
        assertTrue(MonthlyGoalRepository(db).goals().first().isEmpty())
        assertEquals(0, sqlite.query("PRAGMA foreign_key_check").use { it.count })
        assertEquals(listOf(listOf("ok")), sqlite.query("PRAGMA integrity_check").values())

        val store = AttachmentStore(db, context, blobs)
        val attachments = listOf(requireNotNull(store.forFuel(3))) + store.forMaintenance(1)
        assertEquals(3, attachments.size)
        for (attachment in attachments) {
            assertEquals(attachment.byteCount, attachment.file.length())
            val hash = MessageDigest.getInstance("SHA-256").digest(attachment.file.readBytes())
            assertEquals(attachment.sha256, hash.joinToString("") { "%02x".format(it) })
        }
    }

    @Test fun goalsAcceptZeroAndStayIndependentAcrossMonthsAndCurrencies() = runBlocking {
        val month = YearMonth.of(2026, 1)
        val january = MonthlyGoal(monthEpochDay = month.atDay(1).toEpochDay(), currency = "UAH",
            mileageLimitMeters = 0, fuelBudgetMinor = 123_456, maintenanceBudgetMinor = 0, totalBudgetMinor = 123_456)
        val february = MonthlyGoal(monthEpochDay = month.plusMonths(1).atDay(1).toEpochDay(), currency = "USD",
            mileageLimitMeters = 500_000, consumptionMillilitersPer100Km = 8_000, priceMillisPerLiter = 1_399)
        val db = open()
        val repository = MonthlyGoalRepository(db)
        repository.save(january)
        repository.save(february)
        val edited = january.copy(fuelBudgetMinor = 0)
        repository.save(edited, expected = january)
        assertTrue(runCatching { repository.save(january, expected = january) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { repository.delete(month, expected = january) }.exceptionOrNull() is IllegalArgumentException)
        for (invalid in listOf(january.copy(monthEpochDay = january.monthEpochDay + 1), january.copy(currency = "ZZZ"),
            january.copy(fuelBudgetMinor = -1), MonthlyGoal(monthEpochDay = january.monthEpochDay, currency = "UAH"))) {
            assertTrue(runCatching { repository.save(invalid, expected = edited) }.exceptionOrNull() is IllegalArgumentException)
        }
        db.close()
        val reopened = MonthlyGoalRepository(open())
        assertEquals(listOf(february, edited), reopened.goals().first())
        reopened.delete(month, expected = edited)
        assertEquals(listOf(february), reopened.goals().first())
    }

    @Test fun concurrentCreatesDoNotReplaceAnExistingMonth() = runBlocking {
        val db = open()
        val first = MonthlyGoalRepository(db)
        val second = MonthlyGoalRepository(db)
        val month = YearMonth.of(2026, 1).atDay(1).toEpochDay()
        val goal = MonthlyGoal(monthEpochDay = month, currency = "UAH", totalBudgetMinor = 5)
        val outcomes = listOf(
            async { runCatching { first.save(goal) } },
            async { runCatching { second.save(goal.copy(totalBudgetMinor = 7)) } }
        ).map { it.await() }
        assertEquals(1, outcomes.count { it.isSuccess })
        assertTrue(outcomes.single { it.isFailure }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(1, first.goals().first().size)
    }

    private fun Cursor.values(): List<List<String?>> = use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { cursor.getString(it) })
        }
    }
}

internal fun AssetManager.copyMonthlyGoalSource(database: File, attachments: File) {
    fun copy(asset: String, destination: File) = open(asset).use { input ->
        destination.outputStream().use { output -> input.copyTo(output) }
    }
    database.parentFile?.mkdirs()
    attachments.mkdirs()
    copy("fixtures/playauto-m4-room-v5.db", database)
    val path = "fixtures/playauto-m4-attachments"
    val names = requireNotNull(list(path))
    check(names.size == 3) { "Expected all three historical M4 attachments" }
    for (name in names) copy("$path/$name", File(attachments, name))
}
