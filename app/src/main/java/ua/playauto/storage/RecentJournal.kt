package ua.playauto

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

private val displayTime = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss", Locale.ROOT)
private val legacyTime = DateTimeFormatter.ofPattern("uuuu dd.MM HH:mm:ss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

internal fun recentJournal(
    saved: String, now: Instant, zone: ZoneId = ZoneId.systemDefault(),
    newEvent: String? = null, display: Boolean = false
): String {
    val cutoff = now.minus(journalRetention)
    val currentYear = now.atZone(zone).year
    val recentYears = cutoff.atZone(zone).year..currentYear
    val existing = saved.lineSequence().mapNotNull { row ->
        val separator = row.indexOf("  ")
        if (separator < 0) return@mapNotNull null
        val stamp = row.substring(0, separator)
        val time = if ('T' in stamp) {
            try { Instant.parse(stamp) } catch (_: DateTimeParseException) { null }
        } else {
            // The old timestamp has no year. Only years intersecting the retention window qualify.
            recentYears.firstNotNullOfOrNull { year ->
                try {
                    LocalDateTime.parse("$year $stamp", legacyTime).atZone(zone).toInstant()
                        .takeIf { it > cutoff && it <= now }
                } catch (_: DateTimeParseException) { null }
            }
        }
        if (time == null || time <= cutoff) null else time to row.substring(separator + 2)
    }
    val rows = if (newEvent == null) existing else sequenceOf(now to newEvent) + existing
    return rows.take(60).joinToString("\n") { (time, message) ->
        val stamp = if (display) displayTime.format(time.atZone(zone)) else time.toString()
        "$stamp  $message"
    }
}
