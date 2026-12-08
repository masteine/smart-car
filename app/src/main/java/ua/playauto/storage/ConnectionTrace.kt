package ua.playauto

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal val journalRetention: Duration = Duration.ofDays(7)

/** The writer and snapshot requests share one queue. Bluetooth callbacks never wait for disk I/O. */
internal class ConnectionTrace(
    directory: File,
    scope: CoroutineScope,
    private val segmentBytes: Long = 2L * 1024 * 1024,
    private val clock: Clock = Clock.systemUTC()
) {
    private val current = File(directory, "connection.log")
    private val previous = File(directory, "connection.previous.log")
    private val lost = AtomicLong()
    private sealed interface Request {
        data object Prune : Request
        data class Entry(val text: String) : Request
        data class Snapshot(val result: CompletableDeferred<String>) : Request
    }
    private val requests = Channel<Request>(512)

    init {
        scope.launch(Dispatchers.IO) {
            for (request in requests) {
                when (request) {
                    Request.Prune -> try {
                        pruneFiles()
                    } catch (_: IOException) {
                        // A later snapshot or daily pass retries. Recording stays available.
                    }
                    is Request.Entry -> {
                        val missing = lost.getAndSet(0)
                        try {
                            val bytes = (lossNotice(missing) + request.text + "\n").toByteArray(Charsets.UTF_8)
                            if (current.exists() && current.length() + bytes.size > segmentBytes &&
                                !current.renameTo(previous)) throw IOException("Cannot rotate diagnostic log")
                            current.appendBytes(bytes)
                        } catch (_: IOException) {
                            lost.addAndGet(missing + 1)
                        }
                    }
                    is Request.Snapshot -> try {
                        pruneFiles()
                        request.result.complete(buildString {
                            if (previous.exists()) append(previous.readText())
                            if (current.exists()) append(current.readText())
                            append(lossNotice(lost.get()))
                        })
                    } catch (error: IOException) {
                        request.result.completeExceptionally(error)
                    }
                }
            }
        }
    }

    private fun pruneFiles() {
        val cutoff = clock.instant().minus(journalRetention)
        for (file in listOf(previous, current)) {
            val temp = File(file.parentFile, "${file.name}.tmp")
            Files.deleteIfExists(temp.toPath())
            if (!file.exists()) continue
            val lines = file.readLines()
            val keep = lines.filter { line ->
                try {
                    Instant.parse(line.substringBefore(' ')).isAfter(cutoff)
                } catch (_: DateTimeParseException) {
                    false
                }
            }
            if (keep.size == lines.size) continue
            if (keep.isEmpty()) {
                Files.delete(file.toPath())
            } else {
                try {
                    temp.bufferedWriter().use { writer ->
                        for (line in keep) {
                            writer.write(line)
                            writer.newLine()
                        }
                    }
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp.toPath())
                }
            }
        }
    }

    suspend fun prune() = requests.send(Request.Prune)

    private fun lossNotice(count: Long) = if (count == 0L) "" else "${clock.instant()} [trace] Пропущено записів: $count\n"

    fun record(message: String) {
        val line = "${clock.instant()} $message"
        if (!requests.trySend(Request.Entry(line)).isSuccess) lost.incrementAndGet()
    }

    suspend fun snapshot(): String {
        val result = CompletableDeferred<String>()
        requests.send(Request.Snapshot(result))
        return result.await()
    }
}
