package ua.playauto

import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConnectionTraceTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun snapshotFollowsQueuedWritesAndSurvivesRotationAndRestart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val directory = files.newFolder()
        try {
            val trace = ConnectionTrace(directory, scope, segmentBytes = 220)
            repeat(10) { trace.record("event-$it " + "x".repeat(70)) }
            val snapshot = trace.snapshot()
            assertFalse(snapshot.contains("event-0"))
            assertTrue(snapshot.indexOf("event-8") in 0 until snapshot.indexOf("event-9"))
            assertTrue(directory.listFiles()!!.sumOf(File::length) <= 440L)
            assertEquals(snapshot, ConnectionTrace(directory, scope).snapshot())
        } finally {
            scope.cancel()
        }
    }

    @Test fun expiryRemovesOldEntriesFromBothSegmentsAndRetainsNewEntries() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val directory = files.newFolder()
        val now = Instant.parse("2026-12-06T16:00:00Z")
        val boundary = now.minus(journalRetention)
        val previous = File(directory, "connection.previous.log")
        val current = File(directory, "connection.log")
        previous.writeText("$boundary expired-at-boundary\n${boundary.plusMillis(1)} kept\n")
        current.writeText("${now.minusSeconds(60)} newer\n${boundary.minusSeconds(1)} expired-after-clock-change\n")
        val other = File(directory, "trips")
        other.writeText("history")
        try {
            val trace = ConnectionTrace(directory, scope, clock = Clock.fixed(now, ZoneOffset.UTC))
            trace.prune()
            val snapshot = trace.snapshot()
            assertFalse(snapshot.contains("expired"))
            assertTrue(snapshot.contains("kept") && snapshot.contains("newer"))
            assertFalse(previous.readText().contains("expired"))
            assertFalse(current.readText().contains("expired"))
            assertEquals("history", other.readText())

            previous.writeText("$boundary completely expired\n")
            assertFalse(trace.snapshot().contains("completely expired"))
            assertFalse(previous.exists())
        } finally {
            scope.cancel()
        }
    }

    @Test fun failedWriteIsReportedAndLaterEventsStillArrive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val directory = File(files.root, "temporary-unavailable")
        try {
            val trace = ConnectionTrace(directory, scope)
            trace.record("first")
            assertTrue(trace.snapshot().contains("Пропущено записів: 1"))
            assertTrue(directory.mkdir())
            trace.record("next")
            val snapshot = trace.snapshot()
            assertTrue(snapshot.contains("Пропущено записів: 1"))
            assertTrue(snapshot.contains("next"))
        } finally {
            scope.cancel()
        }
    }
}
