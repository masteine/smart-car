package ua.playauto

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class RecentJournalTest {
    private val now = Instant.parse("2027-01-03T12:34:56Z")
    private val zone = ZoneId.of("Europe/Kyiv")

    @Test fun legacyRowsMigrateAcrossNewYearAndKeepReadableLocalTime() {
        val old = "03.01 10:00:00  today\n31.12 23:59:58  previous year\n" +
            "27.12 14:34:56  expired\n28.02 10:15:00  too old\n31.02 01:00:00  invalid\nunreadable"
        val kept = recentJournal(old, now, zone)
        assertEquals("2027-01-03T08:00:00Z  today\n2026-12-31T21:59:58Z  previous year", kept)
        assertEquals("03.01 10:00:00  today\n31.12 23:59:58  previous year",
            recentJournal(kept, now, zone, display = true))
        assertEquals(kept, recentJournal(kept, now, ZoneId.of("UTC")))
    }

    @Test fun retentionIsSevenElapsedDaysIncludingAtTheLimit() {
        val saved = "2026-12-27T12:34:56.001Z  fresh\n2026-12-27T12:34:56Z  expired\n" +
            "2026-12-27T12:34:55.999Z  stale"
        assertEquals("2026-12-27T12:34:56.001Z  fresh", recentJournal(saved, now, zone))
        assertEquals("27.12 14:34:56  fresh", recentJournal(saved, now, zone, display = true))
    }

    @Test fun writesAndPruningKeepOnlySixtyNewestRows() {
        val saved = (1..62).joinToString("\n") { "$now  event $it" }
        val appended = recentJournal(saved, now, zone, newEvent = "latest").lines()
        assertEquals(60, appended.size)
        assertEquals("$now  latest", appended.first())
        assertEquals("$now  event 59", appended.last())
        assertEquals("$now  event 60", recentJournal(saved, now, zone).lines().last())
    }
}
