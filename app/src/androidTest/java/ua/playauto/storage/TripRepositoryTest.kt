package ua.playauto

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TripRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-${UUID.randomUUID()}.db"
    private lateinit var db: TripDatabase
    private lateinit var repo: TripRepository

    @Before fun open() {
        db = TripDatabase.builder(context, name).build()
        repo = TripRepository(db)
    }

    @After fun cleanup() {
        db.close()
        context.deleteDatabase(name)
    }

    private suspend fun reopen() {
        db.close()
        open()
        repo.recover()
    }

    @Test fun recordingWithGapAndBackwardWallClockSurvivesRestart() = runBlocking {
        val model = TripCoordinator()
        val writer = TripWriter(repo)
        suspend fun send(ms: Long, input: TripCoordinator.Input) {
            for (effect in model.step(input, ms)) {
                writer.apply(effect, 200_000L - ms, model.source)
            }
        }
        send(0, TripCoordinator.Input.Project(Projection.ON))
        send(0, TripCoordinator.Input.Start("auto"))
        send(0, TripCoordinator.Input.Reading(Pid.SPEED, 0.0))
        send(1_000, TripCoordinator.Input.Project(Projection.OFF))
        send(10_000, TripCoordinator.Input.Reading(Pid.SPEED, 99.0))
        send(21_000, TripCoordinator.Input.Project(Projection.ON))
        send(21_000, TripCoordinator.Input.Reading(Pid.SPEED, 50.0))
        send(96_000, TripCoordinator.Input.Tick)
        reopen()
        val trip = repo.history().first().single()
        assertEquals(200_000L, trip.startedAtUtc)
        assertEquals(21_000L, trip.durationMs)
        assertEquals(2L, trip.count)
        assertEquals(50.0, trip.speed!!, 0.0)
        assertEquals("silence", trip.endReason)
        assertEquals(listOf("gap", "resume", "gap", "end"), repo.events(trip.id).map { it.kind })
    }

    @Test fun reconnectKeepsIdAndRecoveryMakesExactlyOneInterruptedTrip() = runBlocking {
        val model = TripCoordinator()
        val writer = TripWriter(repo)
        suspend fun send(ms: Long, input: TripCoordinator.Input) {
            for (effect in model.step(input, ms)) writer.apply(effect, 200_000 + ms, model.source)
        }
        send(0, TripCoordinator.Input.Start("manual"))
        send(0, TripCoordinator.Input.Reading(Pid.SPEED, 36.0))
        val id = repo.history().first().single().id
        send(1_000, TripCoordinator.Input.Reading(Pid.SPEED, 36.0))
        send(1_100, TripCoordinator.Input.LinkLost("link"))
        send(2_000, TripCoordinator.Input.Reading(Pid.SPEED, 36.0))
        send(3_000, TripCoordinator.Input.Reading(Pid.SPEED, 36.0))
        assertEquals(id, repo.history().first().single().id)
        assertTrue(repo.closedMetrics().first().isEmpty())
        reopen()
        repo.recover()
        val record = repo.closedMetrics().first().single()
        assertEquals("interrupted", record.endReason)
        assertEquals(20.0, record.distanceMeters!!.toDouble(), 0.0)
        assertEquals(listOf("gap", "resume", "end"), repo.events(id).map { it.kind })
        assertEquals("interrupted", repo.events(id).single { it.kind == "end" }.reason)
        val next = repo.begin(210_000, "manual", Pid.TEMP, 22.0)
        assertTrue(next > id)
    }

    @Test fun actualAnchorChangesReplaceAndRestoreOnlyTheOverlappingEstimate() = runBlocking {
        val odometer = MileageRepository(db)
        val day = LocalDate.of(2026, 2, 1)
        val startUtc = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val tripId = repo.begin(startUtc, "manual", Pid.SPEED, 36.0)
        repo.sample(tripId, 1_000, Pid.SPEED, 36.0)
        repo.sample(tripId, 2_000, Pid.SPEED, 36.0)
        repo.finish(tripId, "stop")
        val period = combine(odometer.readings(), repo.closedMetrics()) { readings, trips ->
            Mileage.Timeline(readings, trips).period(ZoneOffset.UTC, day, day)
        }
        assertEquals(20.0, period.first().meters!!.toDouble(), 0.0)
        odometer.save(startUtc + 500, 100)
        val right = odometer.save(startUtc + 1_500, 200)
        val mixed = period.first()
        assertEquals(110.0, mixed.meters!!.toDouble(), 0.0)
        assertEquals(2_000L, mixed.coveredMillis)
        assertEquals(setOf(MileageSource.MANUAL, MileageSource.SPEED), mixed.sources)
        odometer.save(startUtc + 1_500, 250, right)
        assertEquals(160.0, period.first().meters!!.toDouble(), 0.0)
        odometer.delete(right)
        assertEquals(20.0, period.first().meters!!.toDouble(), 0.0)
        repo.delete(tripId)
        assertNull(period.first().meters)
    }

    @Test fun physicalM4FixtureOpensWithAnalyticsAndIntactVehicleRecords() = runBlocking {
        db.close()
        val fixture = context.getDatabasePath(name)
        fixture.parentFile?.mkdirs()
        InstrumentationRegistry.getInstrumentation().context.assets.open("fixtures/playauto-m4-room-v5.db").use { input ->
            fixture.outputStream().use { input.copyTo(it) }
        }
        reopen()
        val records = repo.closedMetrics().first()
        assertEquals(listOf(1L, 2L), records.map { it.id })
        assertEquals(20.0, records.first().distanceMeters!!.toDouble(), 0.0)
        assertEquals("interrupted", records.last().endReason)
        val sqlite = db.openHelper.readableDatabase
        for ((table, count) in mapOf("Sample" to 7, "TripEvent" to 5, "Vehicle" to 1, "FuelEntry" to 2,
            "OdometerReading" to 2, "MaintenanceEntry" to 1, "Attachment" to 3, "ReminderPlan" to 2)) {
            sqlite.query("SELECT count(*) FROM $table").use {
                assertTrue(it.moveToFirst())
                assertEquals(table, count, it.getInt(0))
            }
        }
        sqlite.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        sqlite.query("PRAGMA integrity_check").use {
            assertTrue(it.moveToFirst())
            assertEquals("ok", it.getString(0))
        }
    }

    @Test fun firstSampleIsAtomicAndActiveTripIsUnique() = runBlocking {
        assertTrue(runCatching { repo.begin(500, "manual", Pid.SPEED, Double.NaN) }.isFailure)
        assertTrue(repo.history().first().isEmpty())
        val id = repo.begin(500, "manual", Pid.SPEED, 0.0)
        assertTrue(runCatching { repo.begin(600, "auto", Pid.RPM, 800.0) }.isFailure)
        repo.delete(id)
        val trip = repo.history().first().single()
        assertEquals(id, trip.id)
        assertEquals(1L, trip.count)
        assertEquals(0.0, trip.speed!!, 0.0)
        assertNull(trip.rpm)
    }

    @Test fun extraSensorsRetainTheirValuesAndUnitsAcrossRestart() = runBlocking {
        val id = repo.begin(1000, "manual", Pid.MAF, 3.25)
        repo.sample(id, 1000, Pid.TIMING, -4.5)
        repo.sample(id, 2000, Pid.THROTTLE, 0.0)
        assertTrue(runCatching { repo.sample(id, 3000, Pid.LOAD, 101.0) }.isFailure)
        repo.finish(id, "stop")
        reopen()
        val trip = repo.history().first().single()
        assertEquals(3L, trip.count)
        assertNull(trip.temp)
        assertNull(trip.rpm)
        assertNull(trip.speed)
        db.openHelper.readableDatabase.query("SELECT pid, value, unit FROM Sample ORDER BY sequence").use { rows ->
            for ((pid, value) in listOf(Pid.MAF to 3.25, Pid.TIMING to -4.5, Pid.THROTTLE to 0.0)) {
                assertTrue(rows.moveToNext())
                assertEquals(pid.name, rows.getString(0))
                assertEquals(value, rows.getDouble(1), 0.0)
                assertEquals(pid.unit, rows.getString(2))
            }
        }
    }

    @Test fun gapAndMaximaSurviveReopeningAndDoubleFinish() = runBlocking {
        val id = repo.begin(1000, "auto", Pid.RPM, 1726.0)
        repo.sample(id, 9000, Pid.SPEED, 50.0)
        repo.event(id, 10_000, "gap", "projection_lost")
        repo.event(id, 30_000, "resume", "restored")
        repo.sample(id, 30_000, Pid.SPEED, 25.0)
        repo.sample(id, 30_000, Pid.TEMP, -10.0)
        assertTrue(runCatching { repo.sample(id, 29_999, Pid.SPEED, 80.0) }.isFailure)
        repo.finish(id, "stopped")
        repo.finish(id, "interrupted")
        repo.sample(id, 31_000, Pid.SPEED, 110.0)
        reopen()
        assertEquals(
            Summary(id, 1000, 30_000, "auto", "stopped", 1726.0, 50.0, -10.0, 4, 1),
            repo.history().first().single()
        )
        assertEquals(listOf("gap", "resume", "end"), repo.events(id).map { it.kind })
        assertEquals(0L to 0L, repo.coverage(id, 0))
        assertEquals(1L to 3L, repo.coverage(id, 30_000))
        assertEquals(2L to 4L, repo.coverage(id, 30_001))
        assertEquals(2L to 6L, repo.coverage(id, 60_000))
    }

    @Test fun interruptedTripClosesAtLastSampleAndDeletionCascadesOnlyToItsRows() = runBlocking {
        val first = repo.begin(10_000, "manual", Pid.TEMP, -40.0)
        repo.sample(first, 900, Pid.TEMP, -20.0)
        repo.event(first, 15_900, "gap", "timeout")
        reopen()
        repo.recover()
        val trip = repo.history().first().single()
        assertEquals("interrupted", trip.endReason)
        assertEquals(900L, trip.durationMs)
        assertNull(trip.speed)
        assertEquals(listOf("gap", "end"), repo.events(first).map { it.kind })
        db.openHelper.readableDatabase.query("SELECT endedAtUtc, status FROM Trip").use {
            assertTrue(it.moveToFirst())
            assertEquals(10_900L, it.getLong(0))
            assertEquals("interrupted", it.getString(1))
        }
        db.openHelper.readableDatabase.query("SELECT sequence, value FROM Sample ORDER BY sequence").use {
            assertEquals(2, it.count)
            assertTrue(it.moveToFirst())
            assertEquals(0L, it.getLong(0))
            assertEquals(-40.0, it.getDouble(1), 0.0)
            assertTrue(it.moveToNext())
            assertEquals(1L, it.getLong(0))
            assertEquals(-20.0, it.getDouble(1), 0.0)
        }

        // Wall clock moved backwards between trips. Stale callbacks cannot alter the new trip.
        val second = repo.begin(5000, "auto", Pid.SPEED, 32.0)
        repo.finish(first, "stopped")
        repo.sample(first, 999, Pid.SPEED, 99.0)
        repo.finish(second, "stopped")
        val neighbor = repo.history().first().first()
        assertEquals(second, neighbor.id)
        repo.delete(first)
        reopen()
        assertEquals(neighbor, repo.history().first().single())
        assertTrue(repo.events(first).isEmpty())
        assertEquals(0L to 1L, repo.coverage(first, 10_000))
        assertEquals(1L to 1L, repo.coverage(second, 10_000))
        assertEquals("end", repo.events(second).single().kind)
    }
}
