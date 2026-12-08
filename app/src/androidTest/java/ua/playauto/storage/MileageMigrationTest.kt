package ua.playauto

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MileageMigrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "m1-migration-${UUID.randomUUID()}.db"
    private var database: TripDatabase? = null

    @After fun cleanup() {
        database?.close()
        context.deleteDatabase(name)
    }

    private fun copyFixture() = context.getDatabasePath(name).also { file ->
        file.parentFile?.mkdirs()
        instrumentation.context.assets.open("fixtures/playauto-0.3.1-room-v1.db").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
    }

    @Test fun oldRoomFileMigratesWithoutLosingRowsAndRecoversOnce() = runBlocking {
        copyFixture()
        // Exactly the builder used by PlayAuto, not a test-only migration registration.
        val db = TripDatabase.builder(context, name).build().also { database = it }
        val mileage = MileageRepository(db)
        val trips = TripRepository(db)
        val sqlite = db.openHelper.writableDatabase

        fun rows(query: String): List<List<Any?>> = sqlite.query(query).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add((0 until cursor.columnCount).map { column ->
                        when (cursor.getType(column)) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(column)
                            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(column)
                            Cursor.FIELD_TYPE_STRING -> cursor.getString(column)
                            else -> error("Unexpected fixture column type: ${cursor.getType(column)}")
                        }
                    })
                }
            }
        }

        val tripQuery = """SELECT id, startedAtUtc, startSource, endedAtUtc, durationMs,
            status, endReason, openSlot, rpm, speed, temp, count, gaps, vehicleId FROM Trip ORDER BY id"""
        val sampleQuery = "SELECT tripId, sequence, offsetMs, pid, value, unit FROM Sample ORDER BY tripId, sequence"
        val eventQuery = "SELECT id, tripId, offsetMs, kind, reason FROM TripEvent ORDER BY id"
        val expectedTrips = listOf(
            listOf(1L, 1769896795000L, "auto", 1769896805000L, 10000L, "completed", "stop", null,
                null, 36.0, 84.0, 5L, 1L, 1L),
            listOf(2L, 1769929200000L, "manual", null, 2250L, "recording", null, 1L,
                800.0, 0.0, null, 2L, 1L, 1L)
        )
        val expectedSamples = listOf(
            listOf(1L, 0L, 0L, "SPEED", 36.0, "км/год"),
            listOf(1L, 1L, 1000L, "SPEED", 36.0, "км/год"),
            listOf(1L, 2L, 9000L, "SPEED", 36.0, "км/год"),
            listOf(1L, 3L, 10000L, "SPEED", 36.0, "км/год"),
            listOf(1L, 4L, 10000L, "TEMP", 84.0, "°C"),
            listOf(2L, 0L, 0L, "RPM", 800.0, "об/хв"),
            listOf(2L, 1L, 2250L, "SPEED", 0.0, "км/год")
        )
        val expectedEvents = listOf(
            listOf(1L, 1L, 1000L, "gap", "projection"),
            listOf(2L, 1L, 9000L, "resume", "restored"),
            listOf(3L, 1L, 10000L, "end", "stop"),
            listOf(4L, 2L, 2250L, "gap", "silence")
        )

        assertEquals(listOf(listOf(7L)), rows("PRAGMA user_version"))
        assertTrue(MonthlyGoalRepository(db).goals().first().isEmpty())
        assertTrue(FuelRepository(db).entries().first().isEmpty())
        val vehicle = mileage.vehicle().first()
        assertEquals(1L, vehicle.id)
        assertTrue(vehicle.name.isNotBlank())
        assertEquals(ZoneId.systemDefault().id, vehicle.zoneId)
        assertEquals(listOf(listOf(1L)), rows("SELECT COUNT(*) FROM Vehicle"))
        assertTrue(mileage.readings().first().isEmpty())
        assertEquals(expectedTrips, rows(tripQuery))
        assertEquals(expectedSamples, rows(sampleQuery))
        assertEquals(expectedEvents, rows(eventQuery))
        assertEquals(listOf(listOf("Trip", 2L), listOf("TripEvent", 4L)), rows(
            "SELECT name, seq FROM sqlite_sequence WHERE name IN ('Trip','TripEvent') ORDER BY name"))
        assertTrue(rows("PRAGMA foreign_key_check").isEmpty())
        assertEquals(listOf(listOf("ok")), rows("PRAGMA integrity_check"))
        val legacy = requireNotNull(trips.metrics(1))
        assertEquals(20.0, legacy.distanceMeters!!.toDouble(), 0.0)
        assertEquals(36.0, legacy.averageKmh!!.toDouble(), 0.0)
        assertEquals(TripCoverage(2_000, 10_000), legacy.speedCoverage)
        assertEquals(null, legacy.initialCoolantC)
        assertEquals(null, trips.metrics(2))

        trips.recover()
        trips.recover()
        val reopenedTrip = listOf(2L, 1769929200000L, "manual", 1769929202250L, 2250L,
            "interrupted", "interrupted", null, 800.0, 0.0, null, 2L, 1L, 1L)
        assertEquals(listOf(expectedTrips.first(), reopenedTrip), rows(tripQuery))
        assertEquals(expectedSamples, rows(sampleQuery))
        assertEquals(expectedEvents + listOf(listOf(5L, 2L, 2250L, "end", "interrupted")), rows(eventQuery))
        assertEquals(listOf(2L, 1L), trips.history().first().map { it.id })
        val interrupted = requireNotNull(trips.metrics(2))
        assertEquals("interrupted", interrupted.endReason)
        assertEquals(0.0, interrupted.maxKmh!!, 0.0)
        assertEquals(null, interrupted.distanceMeters)

        val newId = trips.begin(1769930000000L, "manual", Pid.RPM, 950.0)
        assertEquals(3L, newId)
        trips.sample(newId, 1000L, Pid.SPEED, 36.0)
        trips.finish(newId, "stop")
        assertEquals(listOf(listOf(3L, 1L, "completed", 2L)), rows(
            "SELECT id, vehicleId, status, count FROM Trip WHERE id = $newId"))
        assertEquals(listOf(listOf(6L, 3L, 1000L, "end", "stop")), rows(
            "SELECT id, tripId, offsetMs, kind, reason FROM TripEvent WHERE tripId = $newId"))
        assertTrue(rows("PRAGMA foreign_key_check").isEmpty())
        db.close()
        val reopened = TripDatabase.builder(context, name).build().also { database = it }
        assertEquals(vehicle, MileageRepository(reopened).vehicle().first())
        assertEquals(listOf(3L, 2L, 1L), TripRepository(reopened).history().first().map { it.id })
    }

    @Test fun migrationPreservesSequenceHighWaterMarksBeyondRemainingIds() = runBlocking {
        val file = copyFixture()
        // Simulate IDs once allocated and then deleted, without changing the shared fixture asset.
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            old.execSQL("UPDATE sqlite_sequence SET seq=21 WHERE name='Trip'")
            old.execSQL("UPDATE sqlite_sequence SET seq=74 WHERE name='TripEvent'")
        }
        val db = TripDatabase.builder(context, name).build().also { database = it }
        val trips = TripRepository(db)
        trips.recover()
        assertEquals(75L, trips.events(2L).last().id)
        val newId = trips.begin(1769930000000L, "manual", Pid.RPM, 950.0)
        assertEquals(22L, newId)
        trips.finish(newId, "stop")
        assertEquals(76L, trips.events(newId).single().id)
        db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { cursor ->
            assertEquals(0, cursor.count)
        }
    }
}
