package ua.playauto

import org.junit.Assert.*
import org.junit.Test
import ua.playauto.TripCoordinator.Input
import ua.playauto.TripCoordinator.Effect

class TripCoordinatorTest {
    private val c = TripCoordinator()
    private val auto = Input.Start("auto")
    private val on = Input.Project(Projection.ON)
    private val off = Input.Project(Projection.OFF)
    private val unknown = Input.Project(Projection.UNKNOWN)
    private val zero = Input.Reading(Pid.SPEED, 0.0)
    private fun start() {
        c.step(on, 0)
        assertEquals(listOf(Effect.Connect), c.step(auto, 0))
        assertTrue(c.step(on, 0).isEmpty())
        assertTrue(c.step(auto, 0).isEmpty())
        assertEquals(listOf(Effect.Accept(zero, true, 0)), c.step(zero, 0))
    }

    @Test fun boundedWaitWithoutProjection() {
        c.step(auto, 0)
        c.step(unknown, 10)
        c.step(off, 15)
        assertTrue(c.step(zero, 20).isEmpty())
        assertEquals(listOf(Effect.End("waiting_timeout")), c.step(Input.Tick, 90_000))
    }

    @Test fun projectionDuringWaitStartsExactlyOneAutomaticTrip() {
        assertTrue(c.step(auto, 0).isEmpty())
        assertEquals(Phase.WAITING, c.phase)
        assertTrue(c.step(zero, 10).isEmpty())
        assertEquals(listOf(Effect.Connect), c.step(on, 89_999))
        assertTrue(c.step(on, 90_000).isEmpty())
        assertTrue(c.step(auto, 90_001).isEmpty())
        assertEquals(listOf(Effect.Accept(zero, true, 0)), c.step(zero, 90_002))
        assertEquals("auto", c.source)
    }

    @Test fun coldStartAfterBudgetDoesNotGuessNewCycle() {
        c.step(on, 0)
        c.step(auto, 0)
        assertEquals(listOf(Effect.End("budget")), c.step(zero, 45_000))
        val restarted = TripCoordinator(c.blocked)
        restarted.step(auto, 0)
        restarted.step(unknown, 1)
        assertEquals(listOf(Effect.End("blocked")), restarted.step(on, 2))
        assertEquals(listOf(Effect.Connect), restarted.step(Input.Start("manual"), 3))
    }

    @Test fun manualStopNeedsConfirmedDisconnectEvenAcrossRestart() {
        start()
        c.step(Input.Halt("stop"), 1)
        c.step(unknown, 2)
        c.step(on, 3)
        assertEquals(listOf(Effect.End("blocked")), c.step(auto, 4))
        c.step(off, 5)
        val next = TripCoordinator(c.blocked)
        next.step(on, 0)
        assertEquals(listOf(Effect.Connect), next.step(auto, 1))
    }

    @Test fun recoveryNeedsProjectionAndFreshValue() {
        start()
        c.step(unknown, 1_000)
        assertTrue(c.step(zero, 2_000).isEmpty())
        c.step(on, 59_000)
        assertEquals(Phase.GRACE, c.phase)
        assertEquals(listOf(Effect.Event(60_000, "resume", "restored"),
            Effect.Accept(zero, false, 60_000)), c.step(zero, 60_000))
    }

    @Test fun exactDeadlineAndDelayedTimerCloseOnce() {
        start()
        assertEquals(listOf(Effect.Event(0, "gap", "silence")), c.step(Input.Tick, 15_000))
        assertEquals(listOf(Effect.End("silence")), c.step(zero, 75_000))
        assertTrue(c.step(Input.Tick, 80_000).isEmpty())
        assertTrue(c.step(zero, 90_000).isEmpty())
    }

    @Test fun manualRecordingIgnoresProjectionAndDelayedTickUsesLastReading() {
        c.step(Input.Start("manual"), 100)
        c.step(zero, 500)
        c.step(off, 1_000)
        assertEquals(Phase.RECORDING, c.phase)
        assertEquals(listOf(Effect.Event(0, "gap", "silence"), Effect.End("silence")),
            c.step(Input.Tick, 80_000))
    }

    @Test fun testDoesNotCreateTripAndRevocationStopsImmediately() {
        c.step(Input.Start("test"), 0)
        assertEquals(listOf(Effect.Accept(zero, false, 0), Effect.End("test_ok")), c.step(zero, 1))
        c.step(Input.Start("manual"), 2)
        assertEquals(listOf(Effect.End("permission")), c.step(Input.Halt("permission"), 3))
        assertTrue(c.step(zero, 4).isEmpty())
    }
}
