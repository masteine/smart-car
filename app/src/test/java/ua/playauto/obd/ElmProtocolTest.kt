package ua.playauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ElmProtocolTest {
    private val map = "7E8 06 41 00 08 18 00 00"
    private val ecu = EcuSelection().apply { supported(map) }

    private fun fails(code: String, action: () -> Unit) {
        assertEquals(code, assertThrows(ObdFailure::class.java, action).code)
    }

    @Test fun referenceValuesAndRealZero() {
        assertEquals(setOf(Pid.RPM, Pid.SPEED, Pid.TEMP), ecu.supported("0100\rSEARCHING...\r$map"))
        assertEquals(1726.0, ecu.value("01 0C\r\n7E8 04 41 0C 1A F8\r", Pid.RPM), 0.0)
        assertEquals(50.0, ecu.value("7E8 03 41 0D 32 00 00 00 00", Pid.SPEED), 0.0)
        assertEquals(83.0, ecu.value("7E80341057B", Pid.TEMP), 0.0)
        assertEquals(0.0, ecu.value("7e8 03 41 0d 00", Pid.SPEED), 0.0)
    }

    @Test fun sourceAndMapAreConsistentEvenAfterReconnect() {
        val fresh = EcuSelection()
        assertEquals(setOf(Pid.RPM), fresh.supported("7E9 06 41 00 08 08 00 00\r7E8 06 41 00 00 10 00 00"))
        assertEquals(1.25, fresh.value("7E9 04 41 0C 00 08\r7E8 04 41 0C 00 05", Pid.RPM), 0.0)
        fails("ecu_missing") { fresh.supported(map.replace("7E8", "7E9")) }
        fails("ecu_missing") { fresh.value("7E9 04 41 0C 00 08", Pid.RPM) }
        fails("ambiguous") { fresh.value("7E8 04 41 0C 00 08\r7E8 04 41 0C 00 05", Pid.RPM) }
        fails("ambiguous") { EcuSelection().supported(map.replace("7E8", "7EA") + "\r" + map.replace("7E8", "7E9")) }
        fails("unsupported") { ecu.supported("7E8 06 41 00 00 00 00 00") }
    }

    @Test fun extendedAddress() {
        val extended = EcuSelection()
        extended.supported(map.replace("7E8", "18 DA F1 10"))
        assertEquals(-40.0, extended.value("18DAF110 03 41 05 00", Pid.TEMP), 0.0)
    }

    @Test fun extendedReadingsUseOnlyTheirAdvertisedBitsAndCorrectPayloadWidths() {
        val rows = listOf(
            Triple(Pid.LOAD, "03 41 04 99", 60.0),
            Triple(Pid.MAP_PRESSURE, "03 41 0B 5B", 91.0),
            Triple(Pid.TIMING, "03 41 0E 7F", -0.5),
            Triple(Pid.INTAKE_TEMP, "03 41 0F 23", -5.0),
            Triple(Pid.MAF, "04 41 10 01 23", 2.91),
            Triple(Pid.THROTTLE, "03 41 11 FF", 100.0),
            Triple(Pid.RUN_TIME, "04 41 1F FF FF", 65535.0)
        )
        assertEquals(Pid.entries.toSet(), ecu.supported("7E8 06 41 00 18 3F 80 02"))
        for ((pid, data, expected) in rows) {
            val frame = "7E8 $data"
            assertEquals(expected, ecu.value(frame, pid), 0.000001)
            fails("truncated") { ecu.value(frame.dropLast(3), pid) }
            val trace = ElmWireTrace(pid.command)
            frame.forEach { trace.append(it.code) }
            assertEquals("bytes=${frame.length} wire=$frame", trace.render())
        }
        assertEquals(setOf(Pid.LOAD, Pid.RUN_TIME), ecu.supported("7E8 06 41 00 10 00 00 02"))
        val mixed = EcuSelection()
        assertEquals(setOf(Pid.SPEED), mixed.supported("7E8 06 41 00 10 00 00 02\r7E9 06 41 00 00 08 00 00"))
        assertEquals("7E9", mixed.source)
    }

    @Test fun searchStatusAndNegativeReplyDoNotHideTheEngineResponse() {
        val fresh = EcuSelection()
        val raw = "0100\rSEARCHING...$map\r7E9 03 7F 01 11 00 00 00 00"
        assertEquals(setOf(Pid.RPM, Pid.SPEED, Pid.TEMP), fresh.supported(raw))
        assertEquals(50.0, fresh.value("7E8 03 41 0D 32", Pid.SPEED), 0.0)
        fails("unsupported") { EcuSelection().supported("7E9 03 7F 01 11") }
        fails("truncated") { EcuSelection().supported("7E9 03 7F 01") }
        fails("bus_error") { fresh.supported("SEARCHING...CAN ERROR") }
        fails("stopped") { fresh.supported("STOPPED") }
        fails("no_data") { fresh.supported("SEARCHING...NO DATA") }
    }

    @Test fun negativeReplyWithoutPciDoesNotHideTheEngineResponse() {
        val fresh = EcuSelection()
        val refusal = "7E9 7F 01 11"
        val supported = fresh.supported("7E8 41 00 08 18 00 00\r$refusal")
        assertEquals(setOf(Pid.RPM, Pid.SPEED, Pid.TEMP), supported)
        assertEquals("7E8", fresh.source)
        assertEquals(50.0, fresh.value("$refusal\r7E8 41 0D 32", Pid.SPEED), 0.0)
        fails("unsupported") { EcuSelection().supported(refusal) }
        fails("malformed") { EcuSelection().supported("$map\r7E9 7F 01") }
    }

    @Test fun explicitCanLengthAndFormattedPayload() {
        val fresh = EcuSelection()
        assertEquals(setOf(Pid.RPM, Pid.SPEED, Pid.TEMP), fresh.supported("18 DA F1 10 8 06 41 00 08 18 00 00 00"))
        assertEquals(50.0, fresh.value("18DAF110403410D32", Pid.SPEED), 0.0)
        assertEquals(83.0, fresh.value("18DAF110 41 05 7B", Pid.TEMP), 0.0)
        assertEquals(setOf(Pid.RPM, Pid.SPEED, Pid.TEMP), fresh.supported("18DAF110 6 41 00 08 18 00 00"))
        fails("ecu_missing") { fresh.value("7E8 41 0D 32", Pid.SPEED) }
        fails("ambiguous") { ecu.value("7E8 41 0D 32\r7E8 4 03 41 0D 33", Pid.SPEED) }
    }

    @Test fun rejectsInvalidLengthsAndMisidentifiedPayloads() {
        for ((raw, code) in listOf(
            "7E8 8 03 41 0D 32" to "malformed", "7E8 3 03 41 0D 32" to "malformed",
            "7E8 9 03 41 0D 32" to "malformed", "7E8 0 03 41 0D 32" to "malformed",
            "7E8 4 03 41 0 D 32" to "malformed", "7E8 41 0D 32 00" to "malformed",
            "7E8 41 0D" to "truncated", "7E8 41 05 32" to "wrong_pid",
            "7E8 42 0D 32" to "malformed", "41 0D 32" to "malformed"
        )) fails(code) { ecu.value(raw, Pid.SPEED) }
    }

    @Test fun failuresNeverBecomeZero() {
        for ((raw, code) in listOf(
            "010C\r" to "empty", "SEARCHING..." to "searching", "NO DATA" to "no_data",
            "7E8 04 41 0C 1A" to "truncated", "7E8 03 41 05 7B" to "wrong_pid",
            "7E8 04 42 0C 00 00" to "wrong_pid", "7E8 03 41 0C 00 00" to "malformed",
            "7E8 04 41 0C 00 0 0" to "malformed", "41 0C 1A F8" to "malformed",
            "7E8 04 41 0C 1A\r7E9 F8" to "truncated"
        )) fails(code) { ecu.value(raw, Pid.RPM) }
    }

    @Test fun promptRequiredAndSizeBounded() {
        fails("truncated") { "7E8 03 41 05 00".byteInputStream().readPrompt() }
        fails("malformed") { (" ".repeat(4096) + ">").byteInputStream().readPrompt() }
    }
}
