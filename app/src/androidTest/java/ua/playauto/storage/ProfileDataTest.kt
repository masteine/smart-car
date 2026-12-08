package ua.playauto

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import android.net.Uri
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class ProfileDataTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as PlayApp
    private val root = Files.createTempDirectory(app.cacheDir.toPath(), "test-m7-").toFile()
    private val databases = mutableListOf<TripDatabase>()
    private val output = mutableMapOf<String, (File) -> OutputStream>()
    private val backup = uri("backup.zip")
    private val previous = uri("previous.zip")

    private fun uri(name: String) = Uri.parse("content://m7-test/$name")
    private fun file(uri: Uri) = File(root, requireNotNull(uri.lastPathSegment))
    private fun openOutput(uri: Uri): OutputStream = output[uri.lastPathSegment]?.invoke(file(uri)) ?: file(uri).outputStream()

    private inner class Profile(name: String, fixture: Boolean = false, pauseRecorder: Boolean = false) {
        val path = File(root, "$name.db")
        val blobs = File(root, "$name-files").apply { mkdir() }

        init {
            if (fixture) {
                asset("fixtures/playauto-m6-room-v6.db", path)
                val directory = "fixtures/playauto-m4-attachments"
                for (entry in instrumentation.context.assets.list(directory).orEmpty()) {
                    asset("$directory/$entry", File(blobs, entry))
                }
            }
        }

        val db = reopen()
        val store = AttachmentStore(db, app, blobs)
        val data = ProfileData(app, db, store,
            pauseRecorder = if (pauseRecorder) app::pauseProfileRecorder else { block -> block() },
            openInput = { file(it).inputStream() }, openOutput = ::openOutput)
        val repo = TripRepository(db)

        fun reopen() = TripDatabase.builder(app, path.absolutePath).build().also { databases.add(it) }
    }

    @After fun cleanup() {
        databases.forEach { it.close() }
        root.deleteRecursively()
    }

    @Test fun v6FilesTripsAndCalendarSurviveWaitingAndRepeatedRestore() = runBlocking {
        val source = Profile("old", fixture = true)
        val target = Profile("clean")
        assertEquals(7, source.db.openHelper.writableDatabase.version)
        assertNull(source.db.profileRevision().current())
        val reading = MileageRepository(source.db).readings().first().first()
        assertTrue(reading.meters > 0)
        val id = source.repo.begin(Instant.parse("2026-02-01T00:00:01Z").toEpochMilli(), "manual", Pid.SPEED, 36.0)
        val queued = async { source.data.backup(backup) }
        delay(400)
        assertFalse(queued.isCompleted)
        assertFalse(file(backup).exists())
        // Exercise the same sample and event writer used by the live recorder.
        for (offset in 1L..1024L) {
            source.repo.sample(id, offset * 1_000, Pid.SPEED, 36.0)
            if (offset == 511L) source.repo.event(id, offset * 1_000, "gap", "projection")
            if (offset == 515L) source.repo.event(id, offset * 1_000, "resume", "restored")
        }
        assertFalse(queued.isCompleted)
        source.repo.finish(id, "stop")
        withTimeout(20_000) { queued.await() }
        val expected = rows(source.db)
        assertEquals(1_032, expected.getValue("Sample").size)
        assertEquals(8, expected.getValue("TripEvent").size)
        val metrics = source.repo.history().first().map { source.repo.metrics(it.id) }
        val sourceReport = annual(source.db)

        target.data.inspect(backup).use { preview ->
            assertFalse(preview.replacesExisting)
            assertEquals("Europe/Kiev", preview.reportingZone)
            assertEquals(1_032L, preview.counts["Sample"])
            assertEquals(3L, preview.counts["Attachment"])
            target.data.restore(preview)
        }
        assertEquals(expected, rows(target.db))
        assertEquals(metrics, target.repo.history().first().map { target.repo.metrics(it.id) })
        assertEquals(sourceReport, annual(target.db))
        assertEquals(1L, target.db.profileRevision().current())
        for (row in target.db.attachments().all()) {
            assertEquals(row.sha256, ProfileArchive.digest(target.store.file(row)))
        }

        target.data.inspect(backup).use { preview ->
            assertTrue(preview.replacesExisting)
            failure<ProfileReplacementRequired> { target.data.restore(preview) }
            target.data.restore(preview, previous)
        }
        assertEquals(expected, rows(target.db))
        assertEquals(2L, target.db.profileRevision().current())
        val prior = Profile("prior")
        prior.data.inspect(previous).use { prior.data.restore(it) }
        assertEquals(expected, rows(prior.db))
        target.db.close()
        val reopened = target.reopen()
        assertEquals(expected, rows(reopened))
        assertEquals(2L, reopened.profileRevision().current())
        assertEquals(0, reopened.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count })
        assertEquals(
            listOf(listOf("ok")),
            rows(reopened, mapOf("check" to "PRAGMA integrity_check")).getValue("check")
        )
    }

    @Test fun damagedOrForeignArchivesAndFailedPreviousCopiesLeaveLiveProfileUntouched() = runBlocking {
        val source = Profile("from", fixture = true)
        val target = Profile("to", fixture = true)
        MileageRepository(source.db).setZone("Europe/Kyiv")
        source.data.backup(backup)
        val before = rows(target.db)
        val invalid = uri("invalid.zip")
        val bytes = file(backup).readBytes()
        file(invalid).writeBytes(bytes.copyOf(bytes.size - 12))
        failure<InvalidProfileArchive> { target.data.inspect(invalid) }
        assertEquals(before, rows(target.db))

        val unpacked = ProfileArchive.read(file(backup).inputStream(), File(root, "unpacked"))
        val brokenRecords = File(root, "foreign.ndjson")
        brokenRecords.writeText(unpacked.records.readText().replace("[\"TripEvent\",[1,", "[\"TripEvent\",[999,"))
        assertNotEquals(unpacked.records.readText(), brokenRecords.readText())
        ProfileArchive.write(file(invalid), brokenRecords, unpacked.attachments)
        failure<InvalidProfileArchive> { target.data.inspect(invalid) }
        ProfileArchive.write(file(invalid), unpacked.records, unpacked.attachments.entries.drop(1).associate { it.toPair() })
        failure<InvalidProfileArchive> { target.data.inspect(invalid) }
        assertEquals(before, rows(target.db))

        target.data.inspect(backup).use { staged ->
            assertEquals("Europe/Kyiv", staged.reportingZone)
            assertEquals(reportingZone("Europe/Kiev").rules, reportingZone(staged.reportingZone).rules)
            output["previous.zip"] = { throw SecurityException("provider revoked access") }
            failure<SecurityException> { target.data.restore(staged, previous) }
            output["previous.zip"] = { destination ->
                val disk = destination.outputStream()
                object : OutputStream() {
                    override fun write(data: Int) {
                        disk.write(data)
                        throw ErrnoException("write", OsConstants.ENOSPC)
                    }
                    override fun close() = disk.close()
                }
            }
            val diskError = failure<ErrnoException> { target.data.restore(staged, previous) }
            assertEquals(OsConstants.ENOSPC, diskError.errno)
            assertEquals(0L, file(previous).length())
        }
        assertEquals(before, rows(target.db))
        assertNull(target.db.profileRevision().current())
        for (row in target.db.attachments().all()) {
            assertEquals(row.sha256, ProfileArchive.digest(target.store.file(row)))
        }
    }

    @Test fun cancellationAndSqlFailureKeepOldBytesUntilAtomicCommit() = runBlocking {
        val source = Profile("source", fixture = true)
        val target = Profile("target", fixture = true)
        val own = target.db.attachments().all().first { it.fuelEntryId != null }
        val substituted = target.db.attachments().all().first { it.width == 64 }
        val existing = target.store.file(own)
        target.store.file(substituted).copyTo(existing, overwrite = true)
        target.db.openHelper.writableDatabase.execSQL(
            "UPDATE Attachment SET sha256=?, byteCount=?, width=?, height=? WHERE id=?",
            arrayOf<Any?>(substituted.sha256, substituted.byteCount, substituted.width, substituted.height, own.id)
        )
        val before = rows(target.db)
        source.data.backup(backup)
        target.data.inspect(backup).use { staged ->
            val wrote = CountDownLatch(1)
            val resumeWrite = CountDownLatch(1)
            output["previous.zip"] = { destination ->
                val disk = destination.outputStream()
                object : OutputStream() {
                    override fun write(data: Int) {
                        if (wrote.count > 0) {
                            wrote.countDown()
                            check(resumeWrite.await(20, TimeUnit.SECONDS))
                        }
                        disk.write(data)
                    }
                    override fun close() = disk.close()
                }
            }
            val cancelled = async { target.data.restore(staged, previous) }
            try {
                assertTrue(withContext(Dispatchers.IO) { wrote.await(10, TimeUnit.SECONDS) })
                cancelled.cancel()
            } finally { resumeWrite.countDown() }
            cancelled.cancelAndJoin()
            assertEquals(before, rows(target.db))
            assertEquals(substituted.sha256, ProfileArchive.digest(existing))
            output.remove("previous.zip")

            val sql = target.db.openHelper.writableDatabase
            sql.execSQL("""CREATE TRIGGER fail_revision BEFORE UPDATE ON ProfileRevision
                BEGIN SELECT RAISE(ABORT, 'simulated interruption before commit'); END""")
            failure<SQLiteConstraintException> { target.data.restore(staged, previous) }
            assertEquals(before, rows(target.db))
            val reopened = target.reopen()
            try { assertEquals(before, rows(reopened)) } finally { reopened.close() }
            assertEquals(substituted.sha256, ProfileArchive.digest(existing))
            assertEquals(0L, target.db.profileWrites.epoch.value)
            sql.execSQL("DROP TRIGGER fail_revision")
            target.data.restore(staged, previous)
        }
        assertEquals(rows(source.db), rows(target.db))
        val restored = target.db.attachments().find(own.id)!!
        assertEquals(own.sha256, ProfileArchive.digest(target.store.file(restored)))
        val rollback = Profile("rollback")
        rollback.data.inspect(previous).use { rollback.data.restore(it) }
        assertEquals(before, rows(rollback.db))
        val old = rollback.db.attachments().find(own.id)!!
        assertEquals(substituted.sha256, ProfileArchive.digest(rollback.store.file(old)))
    }

    @Test fun realRecorderRequestsAndStaleFuelCannotMutateDuringReplacement() = runBlocking {
        val source = Profile("incoming", fixture = true)
        val target = Profile("current", fixture = true, pauseRecorder = true)
        source.data.backup(backup)
        val active = target.repo.begin(System.currentTimeMillis(), "manual", Pid.RPM, 950.0)
        val reading = FuelRepository(target.db, target.store).entries().first().first()
        val adapter = "02:00:00:00:00:33"
        val vehicle = "02:00:00:00:00:32"
        val original = app.settings
        if (Build.VERSION.SDK_INT >= 31)
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.BLUETOOTH_CONNECT)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { app.configure(original.copy(elm = adapter, carDevices = setOf(vehicle), auto = true)) }
                target.data.inspect(backup).use { staged ->
                    val token = target.db.profileWrites.epoch.value
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    output["previous.zip"] = { destination ->
                        val disk = destination.outputStream()
                        object : OutputStream() {
                            override fun write(data: Int) {
                                if (entered.count > 0) {
                                    entered.countDown()
                                    check(release.await(20, TimeUnit.SECONDS))
                                }
                                disk.write(data)
                            }
                            override fun close() = disk.close()
                        }
                    }
                    val action = async { target.data.restore(staged, previous) }
                    val repo = FuelRepository(target.db, target.store)
                    try {
                        delay(400)
                        assertEquals(1L, entered.count)
                        assertFalse(action.isCompleted)
                        target.repo.finish(active, "stop")
                        assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) })
                        scenario.onActivity {
                            app.start("manual")
                            val device = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(vehicle)
                            CarWakeReceiver().onReceive(app, Intent(BluetoothDevice.ACTION_ACL_CONNECTED)
                                .putExtra(BluetoothDevice.EXTRA_DEVICE, device))
                        }
                        val oldWrite = async(start = CoroutineStart.UNDISPATCHED) {
                            runCatching {
                                withContext(ExpectedProfileEpoch(token)) {
                                    repo.save(reading.copy(comment = "stale edit"), false, expected = reading)
                                }
                            }
                        }
                        delay(300)
                        assertEquals(Phase.IDLE, app.live.value.phase)
                        assertFalse(oldWrite.isCompleted)
                        assertEquals(reading, repo.entries().first().first())
                        release.countDown()
                        action.await()
                        assertTrue(oldWrite.await().exceptionOrNull() is ProfileChangedException)
                        failure<ProfileChangedException> {
                            withContext(ExpectedProfileEpoch(token)) {
                                repo.save(reading.copy(comment = "late stale edit"), false, expected = reading)
                            }
                        }
                        val reloaded = repo.entries().first().first()
                        assertEquals(reading, reloaded)
                        repo.save(reloaded.copy(comment = "fresh edit"), false, expected = reloaded)
                        assertEquals("fresh edit", repo.entries().first().first().comment)
                    } finally { release.countDown() }
                }
            } finally {
                scenario.onActivity {
                    app.start("stop")
                    app.configure(original)
                }
            }
        }
    }

    @Test fun exportsStructuredRowsWithUnitsAndCsvProtection() = runBlocking {
        val source = Profile("export", fixture = true)
        val fuel = FuelRepository(source.db, source.store)
        val row = fuel.entries().first().first()
        val value = " =SUM(1,2) \"АЗС\"\nдругий рядок"
        fuel.save(row.copy(comment = value.trim()), false, expected = row)
        val json = uri("export.json")
        val csv = uri("csv.zip")
        source.data.export(json, csv = false)
        source.data.export(csv, csv = true)
        val export = JSONObject(file(json).readText())
        val metadata = export.getJSONObject("metadata")
        assertEquals(1, metadata.getInt("formatVersion"))
        assertEquals("Europe/Kiev", metadata.getString("reportingZone"))
        assertEquals(2, metadata.getJSONObject("currencyMinorDigits").getInt("UAH"))
        val tables = export.getJSONObject("tables")
        assertEquals(11, tables.length())
        assertEquals(7, tables.getJSONArray("Sample").length())
        assertEquals(5, tables.getJSONArray("TripEvent").length())
        assertTrue(tables.getJSONArray("FuelEntry").toString().contains(JSONObject.quote(value.trim()).drop(1).dropLast(1)))
        ZipFile(file(csv)).use { zip ->
            assertEquals(12, zip.size())
            val text = zip.getInputStream(zip.getEntry("FuelEntry.csv")).bufferedReader().use { it.readText() }
            assertTrue(text.startsWith("\uFEFF\"id\","))
            assertTrue(text.contains("\"'=SUM(1,2) \"\"АЗС\"\"\nдругий рядок\""))
            val manifest = zip.getInputStream(zip.getEntry("metadata.json")).bufferedReader().use { JSONObject(it.readText()) }
            assertEquals(metadata.getJSONObject("counts").toString(), manifest.getJSONObject("counts").toString())
        }
    }

    private fun asset(path: String, destination: File) {
        instrumentation.context.assets.open(path).use { source -> destination.outputStream().use { source.copyTo(it) } }
    }

    private suspend inline fun <reified T : Throwable> failure(crossinline block: suspend () -> Unit): T {
        try { block() } catch (error: Throwable) {
            if (error is T) return error
            throw error
        }
        fail("Expected ${T::class.java.simpleName}")
        error("unreachable")
    }

    private fun rows(db: TripDatabase, queries: Map<String, String> = ProfileRecords.tables.associate { it.name to it.select } +
        ("sequences" to "SELECT name, seq FROM sqlite_sequence ORDER BY name")): Map<String, List<List<Any?>>> =
        queries.mapValues { (_, sql) ->
            db.openHelper.readableDatabase.query(sql).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add((0 until cursor.columnCount).map {
                        when (cursor.getType(it)) {
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(it)
                            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(it)
                            Cursor.FIELD_TYPE_STRING -> cursor.getString(it)
                            else -> null
                        }
                    })
                }
            }
        }

    private suspend fun annual(db: TripDatabase): AnnualReport {
        val mileage = MileageRepository(db)
        val zone = reportingZone(mileage.vehicle().first().zoneId)
        return VehicleAnalytics(zone, LocalDate.of(2026, 12, 7), mileage.readings().first(),
            FuelRepository(db).entries().first(),
            MaintenanceRepository(db, AttachmentStore(db, app, File(root, "unused"))).entries().first().map { it.entry },
            TripRepository(db).closedMetrics().first()).annual(2026)
    }
}
