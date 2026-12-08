package ua.playauto

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MileageRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "m1-mileage-${UUID.randomUUID()}.db"
    private lateinit var db: TripDatabase
    private lateinit var mileage: MileageRepository

    @Before fun open() {
        db = TripDatabase.builder(context, name).build()
        mileage = MileageRepository(db)
    }

    @After fun cleanup() {
        db.close()
        context.deleteDatabase(name)
    }

    private fun reopen() {
        db.close()
        open()
    }

    private suspend fun history() = mileage.readings().first().sortedBy { it.measuredAtUtc }

    private suspend fun rejects(block: suspend () -> Long) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected validation error, got $error", error is IllegalArgumentException)
    }

    @Test fun manualReadingsValidateBothNeighborsAndPersistEditsAndDeletes() = runBlocking {
        assertTrue(history().isEmpty())
        val first = mileage.save(1000L, 100_000_000L)
        val last = mileage.save(3000L, 100_040_000L)
        val middle = mileage.save(2000L, 100_020_000L)
        assertEquals(first, mileage.save(1000L, 100_000_000L))
        rejects { mileage.save(1000L, 100_000_001L) }
        rejects { mileage.save(500L, -1L) }
        rejects { mileage.save(System.currentTimeMillis() + 86_400_000L, 100_050_000L) }
        rejects { mileage.save(1500L, 99_999_999L) }
        rejects { mileage.save(2500L, 100_040_001L) }
        rejects { mileage.save(2000L, 100_050_000L, middle) }
        rejects { mileage.save(2000L, 99_000_000L, middle) }
        rejects { mileage.save(1000L, 100_000_000L, middle) }
        assertEquals(listOf(first, middle, last), history().map { it.id })
        assertEquals(listOf(100_000_000L, 100_020_000L, 100_040_000L), history().map { it.meters })

        // A corrected measurement can move chronologically, provided both new neighbors remain valid.
        assertEquals(middle, mileage.save(2100L, 100_030_000L, middle))
        val zero = mileage.save(2500L, 100_030_000L)
        assertEquals(listOf(first, middle, zero, last), history().map { it.id })
        assertEquals(listOf(30_000L, 0L, 10_000L), history().zipWithNext { a, b -> b.meters - a.meters })
        mileage.delete(middle)
        val beforeReopen = history()
        assertEquals(listOf(30_000L, 10_000L), beforeReopen.zipWithNext { a, b -> b.meters - a.meters })
        assertTrue(beforeReopen.all { it.vehicleId == 1L && it.source == MileageSource.MANUAL })
        reopen()
        assertEquals(beforeReopen, history())
        mileage.delete(zero)
        assertEquals(listOf(first, last), history().map { it.id })
        assertEquals(40_000L, history().last().meters - history().first().meters)
    }

    @Test fun conflictingConcurrentWritesAreSerializedAndRecordedTripsRemainIntact() = runBlocking {
        val trips = TripRepository(db)
        val first = mileage.save(1000L, 100_000L)
        mileage.save(4000L, 200_000L)
        val tripId = trips.begin(1000L, "manual", Pid.RPM, 950.0)
        val results = coroutineScope {
            val older = async(Dispatchers.Default) { runCatching { mileage.save(2000L, 150_000L) } }
            val newer = async(Dispatchers.Default) { runCatching { mileage.save(3000L, 125_000L) } }
            val writer = async(Dispatchers.Default) {
                trips.sample(tripId, 10L, Pid.SPEED, 40.0)
                trips.event(tripId, 11L, "gap", "projection")
                trips.sample(tripId, 30L, Pid.SPEED, 50.0)
                trips.finish(tripId, "stop")
            }
            val values = listOf(older, newer).awaitAll()
            writer.await()
            values
        }
        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.single { it.isFailure }.exceptionOrNull() is IllegalArgumentException)
        val committed = history()
        assertEquals(3, committed.size)
        assertEquals(first, committed.first().id)
        assertTrue(committed.zipWithNext().all { (a, b) -> a.meters <= b.meters })

        reopen()
        assertEquals(committed, history())
        val recorded = TripRepository(db)
        assertEquals(Summary(tripId, 1000L, 30L, "manual", "stop", 950.0, 50.0,
            null, 3L, 1L), recorded.history().first().single())
        assertEquals(listOf("gap", "end"), recorded.events(tripId).map { it.kind })
        db.openHelper.readableDatabase.query("SELECT vehicleId FROM Trip").use { cursor ->
            assertEquals(1, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals(1L, cursor.getLong(0))
        }
    }

    @Test fun reportUsesCommittedReadingsAndRecalculatesAfterCorrectionDeletionAndReopen() = runBlocking {
        val zone = ZoneId.of(mileage.vehicle().first().zoneId)
        val january31 = LocalDate.of(2025, 1, 31)
        fun utc(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
        suspend fun distance() = Mileage.period(history(), zone, january31, january31)
        fun assertMeters(expected: Long, period: MileagePeriod) {
            assertEquals(0, BigDecimal.valueOf(expected).compareTo(requireNotNull(period.meters)))
        }

        mileage.save(utc(january31), 100_000_000L)
        mileage.save(utc(january31.plusDays(2)), 100_040_000L)
        assertMeters(20_000L, distance())
        assertTrue(distance().estimated)
        val middle = mileage.save(utc(january31.plusDays(1)), 100_030_000L)
        assertMeters(30_000L, distance())
        assertTrue(!distance().estimated)
        mileage.save(utc(january31.plusDays(1)), 100_010_000L, middle)
        assertMeters(10_000L, distance())
        val corrected = distance()
        reopen()
        assertEquals(corrected, distance())
        mileage.delete(middle)
        assertMeters(20_000L, distance())
        assertTrue(distance().estimated)
        val afterDelete = distance()
        reopen()
        assertEquals(afterDelete, distance())
    }

    @Test fun reportingZoneIsSeededOnceAndDoesNotFollowSystemZoneChanges() = runBlocking {
        val oldZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Kiev"))
            reopen() // Create the unopened database builder under this system zone.
            val seeded = mileage.vehicle().first()
            assertEquals(1L, seeded.id)
            assertEquals(ZoneId.systemDefault().id, seeded.zoneId)
            val firstId = mileage.save(1000, 0)
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertTrue(seeded.zoneId != ZoneId.systemDefault().id)
            reopen()
            assertEquals(seeded, mileage.vehicle().first())
            assertEquals(firstId, history().single().id)
            assertEquals(0L, history().single().meters)
            assertTrue(runCatching { mileage.setZone("invalid-zone") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(seeded, mileage.vehicle().first())
            mileage.setZone("America/Los_Angeles")
            assertEquals(seeded.copy(zoneId = "America/Los_Angeles"), mileage.vehicle().first())
            reopen()
            assertEquals("America/Los_Angeles", mileage.vehicle().first().zoneId)
            assertEquals(firstId, history().single().id)
        } finally {
            TimeZone.setDefault(oldZone)
        }
    }
}
