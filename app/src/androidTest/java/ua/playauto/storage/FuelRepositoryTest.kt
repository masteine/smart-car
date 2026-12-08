package ua.playauto

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FuelRepositoryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "m2-fuel-${UUID.randomUUID()}.db"
    private var database: TripDatabase? = null

    @After fun cleanup() {
        database?.close()
        context.deleteDatabase(name)
    }

    private fun open(): TripDatabase = TripDatabase.builder(context, name).build().also { database = it }

    private fun reopen(): TripDatabase {
        database?.close()
        return open()
    }

    private fun copyFixture(asset: String) = context.getDatabasePath(name).also { file ->
        file.parentFile?.mkdirs()
        instrumentation.context.assets.open("fixtures/$asset").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
    }

    private fun entry(utc: Long = 1000L, meters: Long? = 100_000L) = FuelEntry(
        measuredAtUtc = utc, station = "OKKO", fuelType = "А-95", milliliters = 20_500,
        nominalPriceMillis = 80_000, paidMinor = 160_000, discountMinor = 4_000,
        currency = "UAH", odometerMeters = meters, fullTank = true, comment = "тест"
    )

    private fun Cursor.values(): List<List<Any?>> = use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { column ->
                when (cursor.getType(column)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(column)
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(column)
                    Cursor.FIELD_TYPE_STRING -> cursor.getString(column)
                    else -> error("Unexpected column type: ${cursor.getType(column)}")
                }
            })
        }
    }

    @Test fun physicalV2MigratesWithoutChangingAnyPriorRowOrSequence() = runBlocking {
        val file = copyFixture("playauto-m1-room-v2.db")
        val queries = listOf(
            "SELECT * FROM Vehicle ORDER BY id", "SELECT * FROM OdometerReading ORDER BY id",
            "SELECT * FROM Trip ORDER BY id", "SELECT * FROM Sample ORDER BY tripId, sequence",
            "SELECT * FROM TripEvent ORDER BY id", "SELECT * FROM sqlite_sequence ORDER BY name"
        )
        val prior = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { old ->
            assertEquals(2, old.version)
            queries.map { old.rawQuery(it, null).values() }
        }
        val db = open()
        val migrated = db.openHelper.readableDatabase
        assertEquals(7, migrated.version)
        assertEquals(prior, queries.map { migrated.query(it).values() })
        assertEquals(listOf(listOf("ok")), migrated.query("PRAGMA integrity_check").values())
        assertTrue(migrated.query("PRAGMA foreign_key_check").values().isEmpty())
        assertTrue(FuelRepository(db).entries().first().isEmpty())
        val mileage = MileageRepository(db)
        assertEquals("UTC", mileage.vehicle().first().zoneId)
        assertEquals(listOf(2L, 1L), mileage.readings().first().map { it.id })
        val existing = mileage.readings().first().last()
        val fuel = FuelRepository(db)
        val id = fuel.save(entry(existing.measuredAtUtc, existing.meters), true)
        assertEquals(existing.id, fuel.entries().first().single().odometerReadingId)
        assertEquals(2, mileage.readings().first().size)
        val reopened = reopen()
        assertEquals(id, FuelRepository(reopened).entries().first().single().id)
        assertEquals(prior, queries.map { query ->
            // FuelEntry has allocated a new sequence row, unrelated to the prior tables.
            reopened.openHelper.readableDatabase.query(
                if (query.contains("sqlite_sequence")) "SELECT * FROM sqlite_sequence WHERE name != 'FuelEntry' ORDER BY name" else query
            ).values()
        })
    }

    @Test fun v1ToMvpCrudAndAtomicRollbackPreserveConfirmedFacts() = runBlocking {
        copyFixture("playauto-0.3.1-room-v1.db")
        var db = open()
        var fuel = FuelRepository(db)
        var mileage = MileageRepository(db)
        assertTrue(fuel.entries().first().isEmpty())
        val first = fuel.save(entry(), true)
        val second = fuel.save(entry().copy(station = "WOG", milliliters = 29_500, paidMinor = 230_000), true)
        val anchor = mileage.readings().first().single()
        assertEquals(setOf(first, second), fuel.entries().first().map { it.id }.toSet())
        assertTrue(fuel.entries().first().all { it.odometerReadingId == anchor.id })

        // A real SQLite failure after a new anchor was inserted must roll back both writes.
        val sqlite = db.openHelper.writableDatabase
        sqlite.execSQL("""CREATE TRIGGER m2_fail_insert BEFORE INSERT ON FuelEntry
            WHEN NEW.station = 'FAIL' BEGIN SELECT RAISE(ABORT, 'simulated failure'); END""")
        try {
            assertTrue(runCatching { fuel.save(entry(2000L, 200_000L).copy(station = "FAIL"), true) }.isFailure)
            assertEquals(2, fuel.entries().first().size)
            assertEquals(listOf(anchor), mileage.readings().first())
        } finally {
            sqlite.execSQL("DROP TRIGGER m2_fail_insert")
        }
        sqlite.execSQL("""CREATE TRIGGER m2_fail_update BEFORE UPDATE ON FuelEntry
            WHEN NEW.station = 'FAIL' BEGIN SELECT RAISE(ABORT, 'simulated failure'); END""")
        val oldEntry = fuel.entries().first().single { it.id == first }
        try {
            assertTrue(runCatching { fuel.save(oldEntry.copy(station = "FAIL", measuredAtUtc = 2000L,
                odometerMeters = 200_000L), true) }.isFailure)
            assertEquals(oldEntry, fuel.entries().first().single { it.id == first })
            assertEquals(listOf(anchor), mileage.readings().first())
        } finally {
            sqlite.execSQL("DROP TRIGGER m2_fail_update")
        }

        db = reopen()
        fuel = FuelRepository(db)
        mileage = MileageRepository(db)
        assertEquals(oldEntry, fuel.entries().first().single { it.id == first })
        assertEquals(listOf(anchor), mileage.readings().first())
        val changed = oldEntry.copy(paidMinor = 159_999)
        assertEquals(first, fuel.save(changed, false)) // price-only edit keeps the link
        assertEquals(changed, fuel.entries().first().single { it.id == first })
        fuel.delete(second)
        fuel.delete(first)
        assertTrue(fuel.entries().first().isEmpty())
        assertEquals(listOf(anchor), mileage.readings().first())
        val reopened = reopen()
        assertTrue(FuelRepository(reopened).entries().first().isEmpty())
        assertEquals(listOf(anchor), MileageRepository(reopened).readings().first())
        assertEquals(2, TripRepository(reopened).history().first().size)
    }

    @Test fun journalCorrectionsUpdateOrDetachLinksAndConflictsNeverOverwriteFacts() = runBlocking {
        val db = open()
        val fuel = FuelRepository(db)
        val mileage = MileageRepository(db)
        assertEquals(ACTIVE_VEHICLE_ID, mileage.vehicle().first().id)
        val original = mileage.save(1000L, 100_000L)
        val id = fuel.save(entry(), true)
        val saved = fuel.entries().first().single()
        assertEquals(original, saved.odometerReadingId)
        assertTrue(runCatching { fuel.save(saved.copy(odometerMeters = 101_000L), true) }.isFailure)
        assertEquals(saved, fuel.entries().first().single())
        mileage.save(1000L, 101_000L, original)
        assertEquals(saved.copy(odometerMeters = 101_000L), fuel.entries().first().single())
        assertTrue(runCatching { fuel.save(saved.copy(paidMinor = 1), true) }.isFailure)
        assertTrue(runCatching { fuel.save(saved.copy(paidMinor = 1), false, expected = saved) }.isFailure)
        // Correcting the purchase's date creates a new anchor but doesn't delete the old one.
        val updated = fuel.entries().first().single()
        assertEquals(id, fuel.save(updated.copy(measuredAtUtc = 2000L, odometerMeters = 102_000L), true))
        val moved = fuel.entries().first().single()
        assertNotNull(moved.odometerReadingId)
        assertEquals(2, mileage.readings().first().size)
        val newId = requireNotNull(moved.odometerReadingId)
        mileage.save(2100L, 102_000L, newId)
        assertEquals(moved.copy(odometerReadingId = null), fuel.entries().first().single())
        assertTrue(runCatching { fuel.save(moved.copy(paidMinor = 1), true) }.isFailure)
        // Deleting a journal fact also detaches its link; the purchase retains entered kilometers.
        val current = fuel.entries().first().single()
        fuel.save(current.copy(measuredAtUtc = 2100L), true)
        mileage.delete(newId)
        assertNull(fuel.entries().first().single().odometerReadingId)
        assertEquals(102_000L, fuel.entries().first().single().odometerMeters)
        assertEquals(listOf(original), mileage.readings().first().map { it.id })
        assertTrue(db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").values().isEmpty())
    }

    @Test fun invalidInputsAndConcurrentConfirmationsDoNotCreateStrayAnchors() = runBlocking {
        val db = open()
        val fuel = FuelRepository(db)
        val mileage = MileageRepository(db)
        val base = entry()
        val invalid = listOf(base.copy(milliliters = 0), base.copy(paidMinor = -1),
            base.copy(discountMinor = -1), base.copy(nominalPriceMillis = -1), base.copy(currency = "ZZZ"),
            base.copy(odometerMeters = -1), base.copy(odometerMeters = null), base.copy(station = " "),
            base.copy(fuelType = " "), base.copy(vehicleId = 2), base.copy(measuredAtUtc = Long.MAX_VALUE))
        invalid.forEach { value ->
            assertTrue("Expected rejection of $value", runCatching { fuel.save(value, true) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(fuel.entries().first().isEmpty())
        assertTrue(mileage.readings().first().isEmpty())
        val ids = coroutineScope {
            (1..2).map { async(Dispatchers.Default) { fuel.save(base, true) } }.awaitAll()
        }
        assertEquals(2, ids.distinct().size)
        val anchor = mileage.readings().first().single()
        assertTrue(fuel.entries().first().all { it.odometerReadingId == anchor.id })
        val noAnchor = fuel.save(entry(2000L, 90_000L), false)
        assertNull(fuel.entries().first().single { it.id == noAnchor }.odometerReadingId)
        assertEquals(listOf(anchor), mileage.readings().first())
    }
}
