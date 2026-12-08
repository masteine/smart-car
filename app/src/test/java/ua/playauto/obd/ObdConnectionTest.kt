package ua.playauto

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdConnectionTest {
    private class Socket(val hang: String? = null, val replies: Map<String, String> = emptyMap(),
        val hangOnPrompt: Boolean = false) : ObdTransport {
        val closed = CountDownLatch(1)
        val blocked = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        private var pending = ""

        private fun awaitClose() {
            blocked.complete(Unit)
            check(closed.await(3, TimeUnit.SECONDS))
        }

        override fun connect() {
            if (hang == "connect") awaitClose()
        }

        override val output = object : OutputStream() {
            override fun write(b: Int) = error("Expected a complete command")
            override fun write(bytes: ByteArray) {
                check(closed.count == 1L && pending.isEmpty()) { "Overlapping requests" }
                val command = bytes.toString(Charsets.US_ASCII).removeSuffix("\r")
                requests.add(command)
                pending = replies[command] ?: when (command) {
                    "ATZ" -> ">ATZ\rELM327 v1.5\r>"
                    "0100" -> "7E8 06 41 00 00 18 00 00\r>"
                    "010C" -> "NO DATA\r>"
                    "010D" -> "7E8 03 41 0D 32\r>"
                    else -> "OK\r>"
                }
            }
        }

        override val input = object : InputStream() {
            override fun read(): Int = error("Expected buffered read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                // Return the prompt as its own fragment, even after a timeout closed the session.
                if (hang == requests.last() && (!hangOnPrompt || pending == ">")) {
                    awaitClose()
                    return -1
                }
                check(pending.isNotEmpty())
                buffer[offset] = pending.first().code.toByte()
                pending = pending.drop(1)
                return 1
            }
        }

        override fun close() = closed.countDown()
    }

    @Test fun fragmentedResponsesPartialSupportAndNoOverlap() = runBlocking {
        val socket = Socket()
        val trace = mutableListOf<String>()
        val first = CompletableDeferred<Double>()
        val errors = mutableListOf<String>()
        val job = launch {
            collectSession({ socket }, EcuSelection(),
                { assertEquals(setOf(Pid.SPEED, Pid.RPM), it) },
                { pid, value ->
                    assertEquals(Pid.SPEED, pid)
                    first.complete(value)
                }, { _, reason -> errors.add(reason) }, trace = { trace.add(it) })
        }
        assertEquals(50.0, withTimeout(5_000) { first.await() }, 0.0)
        job.cancelAndJoin()
        assertEquals(listOf("ATZ", "ATE0", "ATL0", "ATS1", "ATH1", "ATCAF1", "ATSP0",
            "0100", "010C", "010D"), socket.requests)
        assertEquals(listOf("no_data"), errors)
        assertEquals(0L, socket.closed.count)
        assertTrue(trace.any { it.startsWith("link connected transport=Classic SPP elapsed=") })
        assertTrue(trace.any { it.startsWith("TX 0100\\r timeout=") })
        assertTrue(trace.any { it.contains("wire=>ATZ\\rELM327 v1.5\\r> elapsed=") })
        assertTrue(trace.contains("supported RPM, SPEED"))
        assertTrue(trace.contains("parse 010C error=no_data"))
        assertTrue(trace.contains("sample SPEED=50.0"))
    }

    @Test fun odometerUsesTheActiveSessionAndKeepsPollingAfterUnavailableReadings() = runBlocking {
        val scenarios = listOf(
            "7E9 06 41 A6 00 00 00 01\r7E8 06 41 A6 00 12 D6 87\r>" to 123_456_700L,
            "7E8 41 A6 FF FF FF FF\r>" to 429_496_729_500L,
            "7E9 06 41 A6 00 00 00 01\r>" to null,
            "NO DATA\r>" to null
        )
        for ((reply, expected) in scenarios) {
            val socket = Socket(replies = mapOf("0100" to "7E8 06 41 00 00 08 00 00\r>", "01A6" to reply))
            val requests = Channel<CompletableDeferred<Long?>>(1)
            val speeds = Channel<Double>(Channel.UNLIMITED)
            val trace = mutableListOf<String>()
            val response = CompletableDeferred<Long?>()
            val job = launch {
                collectSession({ socket }, EcuSelection(), {}, { pid, value ->
                    assertEquals(Pid.SPEED, pid)
                    speeds.send(value)
                }, { _, code -> error(code) }, trace = { trace.add(it) }, odometerRequests = requests)
            }
            try {
                withTimeout(5_000) {
                    assertEquals(50.0, speeds.receive(), 0.0)
                    requests.send(response)
                    assertEquals(expected, response.await())
                    assertEquals(50.0, speeds.receive(), 0.0)
                }
            } finally {
                job.cancelAndJoin()
            }
            assertEquals(listOf("0100", "010D", "01A6", "010D"), socket.requests.filter { it.startsWith("01") })
            assertFalse(trace.any { "41 A6" in it })
        }
    }

    @Test fun tracePreservesDelimitersAndMasksUnknownData() {
        val response = "ATZ\rOBDLink ABC123\rAA:BB:CC:DD:EE:FF\nWVWZZZ1JZXW000001\u0000" +
            "7E8 06 49 02 01 57 56 57\r7E8\t03 41 0D 00\r\n>\u0001"
        val wire = ElmWireTrace(Command.SPEED)
        response.forEach { wire.append(it.code) }
        val rendered = wire.render()
        for (secret in listOf("ATZ", "OBDLink", "ABC123", "AA:BB", "WVWZZ", "49 02"))
            assertTrue(rendered, secret !in rendered)
        assertTrue(rendered, rendered.contains("\\07E8 06 [masked"))
        assertTrue(rendered, rendered.endsWith("7E8\\t03 41 0D 00\\r\\n>\\x01"))
        repeat(4096) { wire.append('x'.code) }
        assertTrue(wire.render().length < 1200)
        assertTrue(wire.render().endsWith("…"))
    }

    @Test fun classicConnectFailureDoesNotLogExceptionText() = runBlocking {
        val trace = mutableListOf<String>()
        val socket = Socket()
        val failing = object : ObdTransport by socket {
            override fun connect(): Unit = throw java.io.IOException("AA:BB:CC:DD:EE:FF")
        }
        try {
            collectSession({ failing }, EcuSelection(), {}, { _, _ -> }, { _, _ -> }, trace = { trace.add(it) })
            error("Expected connection failure")
        } catch (error: ObdFailure) {
            assertEquals("spp", error.code)
        }
        assertTrue(trace.any { it.startsWith("session error=spp transport=Classic SPP stage=connect type=IOException elapsed=") })
        assertTrue(trace.none { it.contains("AA:BB") })
    }

    @Test fun malformedFinalLineRetainsSafePrefixAndTokenWidths() {
        val wire = ElmWireTrace(Command.SPEED)
        val response = "X".repeat(3900) + "\r7E8 0Z AA BB\r7E9 4 03 41 0D 32 BADVIN12345678901\r>"
        response.forEach { wire.append(it.code) }
        val output = wire.render()
        assertTrue(output, output.contains("7E8 [masked text(2) hex(2) hex(2)]"))
        assertTrue(output, output.endsWith("7E9 4 03 41 0D 32 [masked text(17)]\\r>"))
        assertTrue(output, !output.contains("BADVIN"))
    }

    @Test fun optionalPidErrorDoesNotBlockTheNextAdvertisedReading() = runBlocking {
        val socket = Socket(replies = mapOf(
            "0100" to "7E8 06 41 00 10 00 00 02\r>",
            "0104" to "NO DATA\r>", "011F" to "7E8 04 41 1F 01 02\r>"
        ))
        val first = CompletableDeferred<Pair<Pid, Double>>()
        val errors = mutableListOf<Pair<Pid, String>>()
        val job = launch {
            collectSession({ socket }, EcuSelection(), {}, { pid, value -> first.complete(pid to value) },
                { pid, reason -> errors.add(pid to reason) })
        }
        try {
            assertEquals(Pid.RUN_TIME to 258.0, withTimeout(5_000) { first.await() })
            assertEquals(listOf(Pid.LOAD to "no_data"), errors)
            assertEquals(listOf("0100", "0104", "011F"), socket.requests.filter { it.startsWith("01") })
        } finally { job.cancelAndJoin() }
    }

    @Test fun slowLinkInterleavesExtraReadingsWithOverduePrimaryReadings() {
        val schedule = PollSchedule(Pid.entries.toSet(), 0L)
        val primary = setOf(Pid.RPM, Pid.SPEED, Pid.TEMP)
        val polls = (0 until 48).map { step ->
            val now = step * 2_000L
            val (pid, due) = schedule.next(now)
            assertTrue(due <= now)
            schedule.started(pid, now)
            pid
        }
        assertTrue(polls.windowed(2).none { window -> window.none { it in primary } })
        assertEquals(Pid.entries.toSet(), polls.toSet())
        for ((pid, period) in listOf(Pid.RPM to 1_000L, Pid.SPEED to 1_000L,
            Pid.TEMP to 5_000L, Pid.MAF to 10_000L)) {
            val single = PollSchedule(setOf(pid), 0L)
            single.started(pid, 25)
            assertEquals(pid to 25 + period, single.next(26))
        }
    }

    @Test fun brandedAdapterAndOptionalFormattingCommandsReachFirstSample() = runBlocking {
        val socket = Socket(replies = mapOf(
            "ATZ" to "ATZ\rOBDLink MX+\r>", "ATS1" to "?\r>", "ATL0" to "?\r>",
            "0100" to "SEARCHING...7E806410000080000\r\n>", "010D" to "7E803410D32\r\n>"
        ))
        val stages = mutableListOf<String>()
        val first = CompletableDeferred<Double>()
        val job = launch {
            collectSession({ socket }, EcuSelection(), {}, { _, value -> first.complete(value) },
                { _, code -> error(code) }, onDiagnostic = { code, _ -> stages.add(code) })
        }
        try {
            assertEquals(50.0, withTimeout(5_000) { first.await() }, 0.0)
            assertEquals(listOf("adapter_linked", "ecu_search"), stages)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun resetPreambleByteWithOrWithoutEchoReachesFirstSample() = runBlocking {
        for (prefix in listOf("ATZ\r", "")) {
            val resetReply = "$prefix\u00FC\r\rELM327 v1.5\r\r>"
            val socket = Socket(replies = mapOf(
                "ATZ" to resetReply, "0100" to "7E8 06 41 00 00 08 00 00\r>"
            ))
            val trace = mutableListOf<String>()
            val first = CompletableDeferred<Pair<Pid, Double>>()
            val job = launch {
                collectSession({ socket }, EcuSelection(), {},
                    { pid, value -> first.complete(pid to value) }, { _, code -> error(code) },
                    trace = { trace.add(it) })
            }
            try {
                assertEquals(Pid.SPEED to 50.0, withTimeout(5_000) { first.await() })
                assertTrue(trace.any { it.startsWith("RX ATZ bytes=") &&
                    it.contains("\\xFC\\r\\rELM327 v1.5\\r\\r>") })
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun malformedResponseIdentifiesCommandAndShapeWithoutRawText() = runBlocking {
        for ((command, reply, expected) in listOf(
            Triple("0100", "7E8 0Z AA BB\r>", "0100 · hex3 текст(2) hex2 hex2"),
            Triple("0100", "\u00FC7E8 06 41 00 00 08 00 00\r>", "0100 · байт 0xFC"),
            Triple("ATZ", "\u0001>", "ATZ · байт 0x1"),
            Triple("ATZ", "ELM\u00FC327 v1.5\r>", "ATZ · байт 0xFC")
        )) {
            val details = mutableListOf<String>()
            val socket = Socket(replies = mapOf(command to reply))
            try {
                collectSession({ socket }, EcuSelection(), {}, { _, _ -> error("Unexpected sample") },
                    { _, _ -> }, onDiagnostic = { _, detail -> detail?.let { details.add(it) } })
                error("Malformed response expected")
            } catch (failure: ObdFailure) {
                assertEquals("malformed", failure.code)
            }
            assertEquals(listOf(expected), details)
        }
    }

    @Test fun serialPaddingAndTabsPreserveCanFrameBoundaries() {
        val raw = "\u0000\t7E8\t06 41 00 00 08 00 00\r\u0000>".byteInputStream().readPrompt()
        assertEquals(setOf(Pid.SPEED), EcuSelection().supported(raw))
    }

    @Test fun failedHeaderSetupStopsBeforeQueryingEcu() = runBlocking {
        val socket = Socket(replies = mapOf("ATH1" to "?\r>"))
        try {
            collectSession({ socket }, EcuSelection(), {}, { _, _ -> error("Unexpected sample") }, { _, _ -> })
            error("Setup failure expected")
        } catch (failure: ObdFailure) {
            assertEquals("elm_setup", failure.code)
        }
        assertEquals("ATH1", socket.requests.last())
    }

    @Test fun connectionFailureKeepsTransportSpecificReasonAndCloses() = runBlocking {
        for ((failure, reason) in listOf(java.io.IOException() to "ble_connect",
            ObdFailure("ble_profile") to "ble_profile")) {
            val socket = Socket()
            val failing = object : ObdTransport by socket {
                override fun connect(): Unit = throw failure
            }
            try {
                collectSession({ failing }, EcuSelection(), {}, { _, _ -> }, { _, _ -> },
                    connectError = "ble_connect")
                error("Expected connection failure")
            } catch (e: ObdFailure) {
                assertEquals(reason, e.code)
            }
            assertEquals(0L, socket.closed.count)
            assertTrue(socket.requests.isEmpty())
        }
    }

    @Test fun cancellationClosesBlockedConnectAndRead() = runBlocking {
        for (step in listOf("connect", "010D")) {
            val socket = Socket(step)
            val job = launch {
                collectSession({ socket }, EcuSelection(), {}, { _, _ -> error("Late sample") }, { _, _ -> })
            }
            withTimeout(5_000) { socket.blocked.await() }
            withTimeout(1_500) { job.cancelAndJoin() }
            assertEquals(0L, socket.closed.count)
        }
    }

    @Test fun timeoutDiscardsLateSampleAndEndsSession() = runBlocking {
        val socket = Socket("010D", hangOnPrompt = true)
        val trace = mutableListOf<String>()
        try {
            collectSession({ socket }, EcuSelection(), {}, { _, _ -> error("Late sample") },
                { _, _ -> }, readTimeoutMs = 300, trace = { trace.add(it) })
            error("Timeout expected")
        } catch (failure: ObdFailure) {
            assertEquals("timeout", failure.code)
        }
        assertTrue(socket.blocked.isCompleted)
        assertEquals("010D", socket.requests.last())
        assertEquals(0L, socket.closed.count)
        assertTrue(trace.any { it.startsWith("RX 010D error=timeout") &&
            it.contains("wire=7E8 03 41 0D 32\\r elapsed=") })
    }
}
