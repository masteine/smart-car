package ua.playauto

import java.time.ZoneId

private const val KYIV = "Europe/Kyiv"
private const val KIEV = "Europe/Kiev"
private val availableZones = ZoneId.getAvailableZoneIds()
internal val reportingZoneIds = availableZones + setOf("UTC", KYIV, KIEV)

/** Resolve renamed IANA rules on older Android without changing the ID stored in the profile. */
internal fun reportingZone(id: String): ZoneId = ZoneId.of(when {
    id == KYIV && id !in availableZones -> KIEV
    id == KIEV && id !in availableZones -> KYIV
    else -> id
})
