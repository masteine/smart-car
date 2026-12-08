package ua.playauto

import android.Manifest
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ReminderRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "m4-reminders-${UUID.randomUUID()}.db"
    private var database: TripDatabase? = null
    private val clock = Clock.fixed(Instant.parse("2025-03-02T22:05:00Z"), ZoneOffset.UTC)
    private val deadline = LocalDate.of(2025, 3, 3).toEpochDay() // Kyiv is already in the next day

    @After fun cleanup() {
        database?.close()
        context.deleteDatabase(name)
    }

    private fun open(): TripDatabase = TripDatabase.builder(context, name).build().also { database = it }

    @Test fun dateAndDistanceThresholdsPersistWithoutDuplicatesAndDeniedDeliveryIsRetried() = runBlocking {
        var db = open()
        var mileage = MileageRepository(db)
        // Earlier Android tzdata uses the historical spelling for the same IANA zone.
        mileage.setZone(if ("Europe/Kyiv" in ZoneId.getAvailableZoneIds()) "Europe/Kyiv" else "Europe/Kiev")
        val dismissed = mutableListOf<Long>()
        var reminders = ReminderRepository(db, clock, dismissed::add)
        val calendarId = reminders.save(ReminderPlan(title = "Шини", dueEpochDay = deadline, intervalDays = 1))
        val distanceId = reminders.save(ReminderPlan(title = "Мастило", dueMeters = 100_000, intervalMeters = 50_000))
        val captured = mutableListOf<Pair<Long, ReminderStatus>>()
        val deliver: (ReminderPlan, ReminderStatus) -> Boolean = { plan, status -> captured.add(plan.id to status) }

        // A speed/GPS estimate can be newer than an actual point, but never satisfies the plan.
        db.mileage().insert(OdometerReading(measuredAtUtc = 50, meters = 1_000_000, source = MileageSource.SPEED))
        assertEquals(setOf(calendarId), reminders.checkDue({ true }, deliver))
        assertEquals(listOf(calendarId to ReminderStatus.DUE), captured)
        assertTrue(reminders.checkDue({ true }, deliver).isEmpty())
        assertTrue(reminders.plans().first().single { it.id == calendarId }.notified)
        assertFalse(reminders.plans().first().single { it.id == distanceId }.notified)

        // Start at an actual value below the threshold, then meet it via linked fuel entry.
        mileage.save(10, 90_000)
        assertTrue(reminders.checkDue({ true }, deliver).isEmpty())
        val fuel = FuelRepository(db)
        fuel.save(FuelEntry(measuredAtUtc = 20, station = "Test", fuelType = "A95", milliliters = 1_000,
            nominalPriceMillis = 50_000, paidMinor = 5_000, currency = "UAH", odometerMeters = 100_000), true)
        assertTrue(reminders.checkDue({ false }, deliver).isEmpty())
        val dueWithoutPermission = reminders.plans().first().single { it.id == distanceId }
        assertEquals(ReminderStatus.DUE, ReminderRules.status(dueWithoutPermission, LocalDate.ofEpochDay(deadline), ReminderRules.latestMeters(mileage.readings().first())))
        assertFalse(dueWithoutPermission.notified)

        // A transient failed post (including mid-flight permission revocation) also doesn't consume the deadline.
        assertTrue(reminders.checkDue({ true }) { _, _ -> false }.isEmpty())
        assertFalse(reminders.plans().first().single { it.id == distanceId }.notified)
        val simultaneous = coroutineScope {
            List(3) { async(Dispatchers.Default) { reminders.checkDue({ true }, deliver) } }.awaitAll()
        }
        assertEquals(listOf(distanceId), simultaneous.flatMap { it.toList() })
        assertEquals(listOf(calendarId to ReminderStatus.DUE, distanceId to ReminderStatus.DUE), captured)

        // Reopen to prove SQLite stores the per-deadline delivery state across processes.
        db.close()
        db = open()
        mileage = MileageRepository(db)
        reminders = ReminderRepository(db, clock, dismissed::add)
        assertTrue(reminders.checkDue({ true }, deliver).isEmpty())
        assertTrue(reminders.plans().first().all { it.notified })

        // Editing text or interval alone must not alert the same deadline a second time.
        val saved = reminders.plans().first().single { it.id == calendarId }
        reminders.save(saved.copy(title = "Шини — сезон", intervalDays = 2), saved.copy(notified = false))
        assertTrue(reminders.checkDue({ true }, deliver).isEmpty())
        assertTrue(reminders.plans().first().single { it.id == calendarId }.notified)

        reminders.complete(calendarId)
        reminders.complete(distanceId)
        val completed = reminders.plans().first()
        assertEquals(deadline + 2, completed.single { it.id == calendarId }.dueEpochDay)
        assertEquals(150_000L, completed.single { it.id == distanceId }.dueMeters)
        assertTrue(completed.none { it.notified })
        assertEquals(listOf(calendarId, distanceId), dismissed)
        // Advance past the new threshold so the same plan gets exactly one new notification.
        mileage.save(30, 150_001)
        assertEquals(setOf(distanceId), reminders.checkDue({ true }, deliver))
        assertTrue(reminders.checkDue({ true }, deliver).isEmpty())
        assertEquals(distanceId to ReminderStatus.OVERDUE, captured.last())

        reminders.delete(calendarId)
        reminders.delete(distanceId)
        assertTrue(reminders.plans().first().isEmpty())
        assertEquals(listOf(calendarId, distanceId, calendarId, distanceId), dismissed)
    }

    @Test fun distanceCannotCompleteWithoutActualAnchorAndChangedDateStartsAnotherDeadline() = runBlocking {
        val db = open()
        val reminder = ReminderRepository(db, clock)
        val id = reminder.save(ReminderPlan(title = "Мастило", dueMeters = 1_000, intervalMeters = 5_000))
        val before = reminder.plans().first().single()
        assertTrue(runCatching { reminder.complete(id) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(before, reminder.plans().first().single())
        val calendar = before.copy(dueMeters = null, intervalMeters = null, dueEpochDay = deadline - 1, intervalDays = 1)
        reminder.save(calendar)
        assertEquals(setOf(id), reminder.checkDue({ true }) { _, _ -> true })
        val posted = reminder.plans().first().single()
        reminder.save(posted.copy(dueEpochDay = requireNotNull(posted.dueEpochDay) - 1))
        assertEquals(setOf(id), reminder.checkDue({ true }) { _, _ -> true })
        assertTrue(reminder.checkDue({ true }) { _, _ -> true }.isEmpty())
    }

    @Test fun androidNotificationAdapterAndStableTagsReflectRuntimePermission() {
        val notifications = ReminderNotifications(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = Long.MAX_VALUE // separate from production reminder rows and other tests
        val plan = ReminderPlan(id = id, title = "Синтетичний тест ТО", dueEpochDay = deadline, intervalDays = 30)
        val allowed = manager.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.getNotificationChannel(ReminderNotifications.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        assertEquals(allowed, notifications.allowed())
        try {
            assertEquals(allowed, notifications.post(plan, ReminderStatus.DUE))
            assertEquals(allowed, notifications.post(plan, ReminderStatus.DUE))
            // Android enqueues notifications asynchronously; this bounds the wait without relying on fixed sleeps.
            val timeout = System.currentTimeMillis() + 3_000
            fun matching() = manager.activeNotifications.count { it.tag == ReminderNotifications.tag(id) && it.id == ReminderNotifications.NOTIFICATION_ID }
            while (allowed && matching() == 0 && System.currentTimeMillis() < timeout) android.os.SystemClock.sleep(25)
            assertEquals(if (allowed) 1 else 0, matching())
        } finally { notifications.cancel(id) }
    }

    @Test fun dailyJobUsesPersistedOfflinePeriodicSchedule() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val existing = scheduler.getPendingJob(ReminderScheduler.JOB_ID)
        try {
            ReminderScheduler.update(context, true)
            val scheduled = requireNotNull(scheduler.getPendingJob(ReminderScheduler.JOB_ID))
            assertTrue(scheduled.isPeriodic)
            assertEquals(86_400_000L, scheduled.intervalMillis)
            assertTrue(scheduled.isPersisted)
            assertNull(scheduled.requiredNetwork)
            assertFalse(scheduled.isRequireCharging)
            assertFalse(scheduled.isRequireDeviceIdle)
            ReminderScheduler.update(context, true)
            assertEquals(scheduled, scheduler.getPendingJob(ReminderScheduler.JOB_ID))
            ReminderScheduler.update(context, false)
            assertNull(scheduler.getPendingJob(ReminderScheduler.JOB_ID))
        } finally { ReminderScheduler.update(context, existing != null) }
    }

    @Test fun appMonitorsCommittedOdometerAndRegistersCalendarJob() = runBlocking {
        val app = context.applicationContext as PlayApp
        val manager = context.getSystemService(NotificationManager::class.java)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        // This test deliberately exercises production app observation, so it runs only on a
        // clean isolated instrumentation profile. Existing user rows are never touched.
        assumeTrue(app.reminders.plans().first().isEmpty() && app.mileage.readings().first().isEmpty())
        val plans = mutableListOf<Long>()
        val anchors = mutableListOf<Long>()
        suspend fun awaitCondition(condition: suspend () -> Boolean) = withTimeout(5_000) {
            while (!condition()) delay(20)
        }
        try {
            val tomorrow = LocalDate.now(ZoneId.of(app.mileage.vehicle().first().zoneId)).plusDays(1)
            val calendarId = app.reminders.save(ReminderPlan(title = "Календарний інтеграційний тест", dueEpochDay = tomorrow.toEpochDay(), intervalDays = 30))
                .also(plans::add)
            val distanceId = app.reminders.save(ReminderPlan(title = "Пробіг інтеграційний тест", dueMeters = 200_000, intervalMeters = 100_000))
                .also(plans::add)
            awaitCondition { scheduler.getPendingJob(ReminderScheduler.JOB_ID) != null }
            val allowed = app.reminderPermissionGranted()
            assertFalse(app.reminders.plans().first().single { it.id == distanceId }.notified)
            val now = System.currentTimeMillis()
            anchors.add(app.mileage.save(now - 10_000, 199_000))
            assertFalse(app.reminders.plans().first().single { it.id == distanceId }.notified)
            anchors.add(app.mileage.save(now - 5_000, 200_000))
            if (allowed) {
                // Never explicitly check: only the production Room invalidation observer may
                // discover the newly committed actual odometer and post this deadline.
                awaitCondition { app.reminders.plans().first().single { it.id == distanceId }.notified }
                awaitCondition { manager.activeNotifications.any { it.tag == ReminderNotifications.tag(distanceId) } }
            } else {
                val current = app.reminders.plans().first().single { it.id == distanceId }
                assertFalse(current.notified)
                assertEquals(ReminderStatus.DUE, ReminderRules.status(current, tomorrow.minusDays(1), ReminderRules.latestMeters(app.mileage.readings().first())))
            }
            app.reminders.delete(calendarId)
            plans.remove(calendarId)
            awaitCondition { scheduler.getPendingJob(ReminderScheduler.JOB_ID) == null }
        } finally {
            plans.forEach { app.reminders.delete(it) }
            anchors.forEach { app.mileage.delete(it) }
        }
    }
}
