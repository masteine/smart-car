package ua.playauto

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class ReminderTest {
    private val today = LocalDate.of(2026, 12, 7)
    private val datePlan = ReminderPlan(title = "Шини", dueEpochDay = today.toEpochDay(), intervalDays = 30)
    private val distancePlan = ReminderPlan(title = "Мастило", dueMeters = 20_000_000, intervalMeters = 5_000_000)

    @Test fun calendarUsesInclusiveLocalDateBoundaryAndNearWarning() {
        assertEquals(ReminderStatus.OK, ReminderRules.status(datePlan, today.minusDays(8), null))
        assertEquals(ReminderStatus.UPCOMING, ReminderRules.status(datePlan, today.minusDays(7), null))
        assertEquals(ReminderStatus.DUE, ReminderRules.status(datePlan, today, null))
        assertEquals(ReminderStatus.OVERDUE, ReminderRules.status(datePlan, today.plusDays(1), null))
        val completed = ReminderRules.next(datePlan.copy(notified = true), today.plusDays(15), null)
        assertEquals(today.plusDays(45).toEpochDay(), completed.dueEpochDay)
        assertFalse(completed.notified)
        assertEquals(today.plusDays(28).toEpochDay(), ReminderRules.next(datePlan, today.minusDays(2), null).dueEpochDay)
    }

    @Test fun distanceRequiresLatestActualAnchorAndResetsFromCompletion() {
        val readings = listOf(
            OdometerReading(measuredAtUtc = 10, meters = 1_000_000),
            OdometerReading(measuredAtUtc = 20, meters = 20_000_000, source = MileageSource.OBD),
            OdometerReading(measuredAtUtc = 30, meters = 30_000_000, source = MileageSource.SPEED),
            OdometerReading(measuredAtUtc = 40, meters = 40_000_000, source = MileageSource.GPS)
        )
        assertEquals(20_000_000L, ReminderRules.latestMeters(readings))
        assertEquals(ReminderStatus.UNKNOWN, ReminderRules.status(distancePlan, today, null))
        assertEquals(ReminderStatus.UNKNOWN, ReminderRules.status(distancePlan, today, ReminderRules.latestMeters(readings.takeLast(2))))
        assertEquals(ReminderStatus.OK, ReminderRules.status(distancePlan, today, 19_499_999))
        assertEquals(ReminderStatus.UPCOMING, ReminderRules.status(distancePlan, today, 19_500_000))
        assertEquals(ReminderStatus.DUE, ReminderRules.status(distancePlan, today, 20_000_000))
        assertEquals(ReminderStatus.OVERDUE, ReminderRules.status(distancePlan, today, 20_000_001))
        val completed = ReminderRules.next(distancePlan.copy(notified = true), today, 21_000_000)
        assertEquals(26_000_000L, completed.dueMeters)
        assertFalse(completed.notified)
        assertThrows(IllegalArgumentException::class.java) { ReminderRules.next(distancePlan, today, null) }
    }

    @Test fun invalidIntervalsAndDeadlineOverflowRejected() {
        val invalid = listOf(
            datePlan.copy(title = " "), datePlan.copy(intervalDays = 0), datePlan.copy(dueEpochDay = null),
            datePlan.copy(dueEpochDay = Long.MAX_VALUE), datePlan.copy(dueMeters = 1), datePlan.copy(intervalMeters = 1),
            distancePlan.copy(intervalMeters = 0), distancePlan.copy(intervalMeters = null), distancePlan.copy(dueMeters = -1),
            distancePlan.copy(intervalDays = 1), distancePlan.copy(vehicleId = 2))
        invalid.forEach { assertThrows("Expected rejection of $it", IllegalArgumentException::class.java) { ReminderRules.validate(it) } }
        assertThrows(IllegalArgumentException::class.java) { ReminderRules.next(distancePlan, today, Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { ReminderRules.next(datePlan, LocalDate.of(9999, 12, 31), null) }
    }
}
