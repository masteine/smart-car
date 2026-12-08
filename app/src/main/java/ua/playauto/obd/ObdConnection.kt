package ua.playauto

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal interface ObdTransport : Closeable {
    fun connect()
    val input: InputStream
    val output: OutputStream
    // Must abort a concurrent blocking connect/write/read, even if called repeatedly.
    override fun close()
}

@SuppressLint("MissingPermission") // Checked immediately before creation; revocation is caught on I/O.
private class Rfcomm(private val context: Context, address: String) : ObdTransport {
    private val socket: BluetoothSocket
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)?.adapter

    init {
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) throw ObdFailure("permission")
        if (bluetooth == null || !bluetooth.isEnabled) throw ObdFailure("bluetooth_off")
        // Secure RFCOMM lets Android prompt for pairing when the picker found a new device.
        val device = bluetooth.getRemoteDevice(address)
        if (device.type == BluetoothDevice.DEVICE_TYPE_LE) throw ObdFailure("spp")
        // connect() performs service discovery for SPP. Never fall back to guessed channels.
        socket = device.createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"))
    }

    override fun connect() {
        if (Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        ) {
            if (bluetooth?.isDiscovering == true) bluetooth.cancelDiscovery()
        }
        socket.connect()
    }
    override val input: InputStream get() = socket.inputStream
    override val output: OutputStream get() = socket.outputStream
    override fun close() = socket.close()
}

suspend fun collectObd(
    context: Context,
    address: String,
    ble: Boolean,
    ecu: EcuSelection,
    onSupported: suspend (Set<Pid>) -> Unit,
    onValue: suspend (Pid, Double) -> Unit,
    onError: suspend (Pid, String) -> Unit,
    onDiagnostic: suspend (String, String?) -> Unit = { _, _ -> },
    trace: (String) -> Unit = {},
    odometerRequests: ReceiveChannel<CompletableDeferred<Long?>>? = null
) = collectSession(
    { if (ble) BleTransport(context, address, trace) else Rfcomm(context, address) },
    ecu, onSupported, onValue, onError,
    connectError = if (ble) "ble_connect" else "spp", onDiagnostic = onDiagnostic, trace = trace,
    odometerRequests = odometerRequests
)

@OptIn(ExperimentalCoroutinesApi::class) // Race the next poll with a one-shot request on the same command stream.
internal suspend fun collectSession(
    open: () -> ObdTransport,
    ecu: EcuSelection,
    onSupported: suspend (Set<Pid>) -> Unit,
    onValue: suspend (Pid, Double) -> Unit,
    onError: suspend (Pid, String) -> Unit,
    readTimeoutMs: Long = 2_500,
    connectError: String = "spp",
    onDiagnostic: suspend (String, String?) -> Unit = { _, _ -> },
    trace: (String) -> Unit = {},
    odometerRequests: ReceiveChannel<CompletableDeferred<Long?>>? = null
) {
    fun now() = System.nanoTime() / 1_000_000
    val started = now()
    val channel = if (connectError == "ble_connect") "BLE" else "Classic SPP"
    var stage = "open"
    var transport: ObdTransport? = null
    try {
        trace("link open transport=$channel")
        // Retain ownership even if cancellation races the return from withContext.
        val socket = withContext(Dispatchers.IO) {
            try {
                open().also { transport = it }
            } catch (error: SecurityException) {
                throw ObdFailure("permission").also { it.initCause(error) }
            } catch (error: IOException) {
                throw ObdFailure(connectError).also { it.initCause(error) }
            }
        }
        stage = "connect"
        trace("link connect transport=$channel timeout=20000ms")
        socket.blocking(20_000, connectError, timeoutCode = connectError,
            onTimeout = { trace("link timeout transport=$channel elapsed=${now() - started}ms") }
        ) { socket.connect() }
        trace("link connected transport=$channel elapsed=${now() - started}ms")
        onDiagnostic("adapter_linked", null)
        stage = "input"
        val input = socket.blocking(readTimeoutMs) { socket.input.buffered() }

        val reported = mutableSetOf<Command>()
        suspend fun reportMalformed(command: Command, error: ObdFailure, raw: String? = null) {
            if (error.code == "malformed" && reported.add(command)) {
                val detail = error.detail ?: raw?.let { responseShape(it, command) }
                onDiagnostic("malformed", listOfNotNull(command.wire, detail).joinToString(" · "))
            }
        }

        suspend fun request(command: Command): String {
            stage = command.wire
            val timeout = when (command) {
                Command.RESET -> 4_000L
                Command.MAP -> 15_000L // automatic protocol search
                else -> readTimeoutMs
            }
            val timeoutCode = when (command) {
                Command.MAP -> "ecu_timeout"
                Command.RESET, Command.ECHO_OFF, Command.LINES_OFF, Command.SPACES,
                Command.HEADERS, Command.FORMAT, Command.PROTOCOL -> "elm_timeout"
                else -> "timeout"
            }
            val wire = ElmWireTrace(command)
            fun replyTrace() = if (command == Command.ODOMETER) "odometer payload omitted" else wire.render()
            val sent = now()
            trace("TX ${command.wire}\\r timeout=${timeout}ms")
            return try {
                val reply = socket.blocking(timeout, timeoutCode = timeoutCode) {
                    socket.output.apply {
                        write((command.wire + "\r").toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                    // Some adapters expose a stray power-on prompt on first connection.
                    val raw = input.readPrompt(wire, command)
                    if (command == Command.RESET && raw.isBlank()) input.readPrompt(wire, command) else raw
                }
                trace("RX ${command.wire} ${replyTrace()} elapsed=${now() - sent}ms")
                reply
            } catch (error: ObdFailure) {
                trace("RX ${command.wire} error=${error.code} ${replyTrace()} elapsed=${now() - sent}ms")
                reportMalformed(command, error)
                throw error
            } catch (cancel: CancellationException) {
                trace("RX ${command.wire} cancelled ${replyTrace()} elapsed=${now() - sent}ms")
                throw cancel
            }
        }

        suspend fun setupReply(command: Command): List<String> {
            val raw = request(command)
            try {
                return responseLines(raw, command)
            } catch (error: ObdFailure) {
                trace("parse ${command.wire} error=${error.code}")
                throw error
            }
        }
        fun rejectSetup(command: Command): Nothing {
            trace("parse ${command.wire} error=elm_setup")
            throw ObdFailure("elm_setup")
        }
        val banner = setupReply(Command.RESET)
        // Compatible adapters may identify themselves with their own product name.
        // Setup acknowledgements and the ECU capability map validate the command channel.
        if ("?" in banner) rejectSetup(Command.RESET)
        for (command in listOf(Command.ECHO_OFF, Command.LINES_OFF, Command.SPACES,
            Command.HEADERS, Command.FORMAT, Command.PROTOCOL)) {
            val reply = setupReply(command)
            // Line endings and spaces are optional because the parser accepts both forms.
            if (reply == listOf("?") && command in setOf(Command.LINES_OFF, Command.SPACES)) continue
            if (reply != listOf("OK")) rejectSetup(command)
        }
        onDiagnostic("ecu_search", null)
        val map = request(Command.MAP)
        val supported = try {
            ecu.supported(map)
        } catch (error: ObdFailure) {
            trace("parse ${Command.MAP.wire} error=${error.code}")
            reportMalformed(Command.MAP, error, map)
            throw error
        }
        trace("supported ${supported.joinToString { it.name }}")
        onSupported(supported)

        val schedule = PollSchedule(supported, now())
        while (true) {
            currentCoroutineContext().ensureActive()
            val (pid, due) = schedule.next(now())
            val wait = due - now()
            val odometer = when {
                odometerRequests == null -> {
                    delay(wait)
                    null
                }
                wait <= 0 -> odometerRequests.tryReceive().getOrNull()
                else -> select {
                    odometerRequests.onReceive { it }
                    onTimeout(wait) { null }
                }
            }
            if (odometer != null) {
                if (odometer.isActive) {
                    try {
                        val raw = request(Command.ODOMETER)
                        val meters = try {
                            ecu.odometerMeters(raw)
                        } catch (error: ObdFailure) {
                            trace("parse ${Command.ODOMETER.wire} error=${error.code}")
                            null
                        }
                        odometer.complete(meters)
                    } finally {
                        odometer.complete(null)
                    }
                }
                continue
            }
            schedule.started(pid, now())
            // A transport failure ends this session. Only complete frames can fail per PID.
            val raw = request(pid.command)
            val value = try {
                ecu.value(raw, pid)
            } catch (error: ObdFailure) {
                trace("parse ${pid.command.wire} error=${error.code}")
                reportMalformed(pid.command, error, raw)
                onError(pid, error.code)
                continue
            }
            trace("sample ${pid.name}=$value")
            onValue(pid, value)
        }
    } catch (error: ObdFailure) {
        val cause = error.cause?.javaClass?.name
        val type = when {
            cause == null -> ""
            cause.startsWith("android.bluetooth.") || cause.startsWith("java.") ->
                " type=${cause.substringAfterLast('.')}"
            else -> " type=I/O"
        }
        trace("session error=${error.code} transport=$channel stage=$stage$type elapsed=${now() - started}ms")
        throw error
    } finally {
        transport?.disconnect()
        trace("session closed transport=$channel elapsed=${now() - started}ms")
    }
}

internal class PollSchedule(supported: Set<Pid>, start: Long) {
    private val due = supported.associateWith { start }.toMutableMap()
    private var primarySinceExtra = 0

    fun next(now: Long): Pair<Pid, Long> {
        // On a slow link, serve up to three overdue primary readings per overdue extra.
        // When neither group is overdue, wake for the earliest deadline.
        val preferPrimary = primarySinceExtra < primaryPids.size
        val preferred = due.asSequence().filter { (pid, time) ->
            time <= now && (pid in primaryPids) == preferPrimary
        }.minByOrNull { it.value }
        return (preferred ?: due.minBy { it.value }).toPair()
    }

    fun started(pid: Pid, now: Long) {
        due[pid] = now + pid.pollIntervalMs
        primarySinceExtra = if (pid in primaryPids) (primarySinceExtra + 1).coerceAtMost(primaryPids.size) else 0
    }
}

private suspend fun ObdTransport.disconnect() = withContext(NonCancellable + Dispatchers.IO) {
    try {
        close()
    } catch (_: IOException) {
        // Preserve the original failure or cancellation.
    }
}

// withTimeout alone cannot interrupt BluetoothSocket. Close before waiting for the I/O
// child to finish, so cancellation never leaves an orphan reader on a previous session.
private suspend fun <T : Any> ObdTransport.blocking(
    timeoutMs: Long, ioCode: String = "link", timeoutCode: String = "timeout",
    onTimeout: () -> Unit = {}, operation: () -> T
): T = supervisorScope {
    val worker = async(Dispatchers.IO) {
        try {
            operation()
        } catch (error: SecurityException) {
            throw ObdFailure("permission").also { it.initCause(error) }
        } catch (error: IOException) {
            throw ObdFailure(ioCode).also { it.initCause(error) }
        }
    }
    try {
        withTimeoutOrNull(timeoutMs) { worker.await() } ?: run {
            onTimeout()
            throw ObdFailure(timeoutCode)
        }
    } finally {
        if (!worker.isCompleted) disconnect()
    }
}

// Describe token widths, without persisting the adapter's arbitrary response text.
internal fun responseShape(raw: String, command: Command): String =
    raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && it.replace(" ", "") != command.wire }
        .take(3).joinToString(" / ") { line ->
            line.split(Regex("\\s+")).take(12).joinToString(" ") { token ->
                if (token.all { it in "0123456789ABCDEFabcdef" }) "hex${token.length}"
                else "текст(${token.length})"
            }
        }

internal fun InputStream.readPrompt(wire: ElmWireTrace? = null, command: Command? = null): String {
    val frame = StringBuilder()
    repeat(4096) {
        val byte = read()
        wire?.append(byte)
        when (byte) {
            -1 -> throw ObdFailure("truncated")
            '>'.code -> return frame.toString()
            0 -> frame.append('\n') // Some serial bridges pad notifications with NUL.
            9 -> frame.append(' ')
            10, 13, in 32..126 -> frame.append(byte.toChar())
            else -> {
                // Some ELM327 adapters send 0xFC before the reset banner, optionally after the echo.
                if (byte == 0xFC && command == Command.RESET &&
                    (frame.isBlank() || (frame.last() in "\r\n" &&
                        frame.trim().toString().equals(Command.RESET.wire, ignoreCase = true)))
                ) return@repeat
                throw ObdFailure("malformed", "байт 0x${byte.toString(16).uppercase()}")
            }
        }
    }
    throw ObdFailure("malformed", "відповідь перевищила 4096 байтів")
}
