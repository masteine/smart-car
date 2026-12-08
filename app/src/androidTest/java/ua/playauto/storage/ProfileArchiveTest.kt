package ua.playauto

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ProfileArchiveTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "m7-archive-${UUID.randomUUID()}").apply { check(mkdir()) }
    private val staging = File(root, "staging")
    private val archive = File(root, "copy.zip")
    private val id = "ac3f1e46-a138-4adf-9b0b-fabbec41a6e0"
    private val attachmentName = "attachments/$id.blob"
    private val records = "{\"zone\":\"Europe/Kyiv\",\"label\":\"Пальне\"}\n".toByteArray()
    private val attachment = ByteArray(71_823) { (it % 137).toByte() }

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun roundTripPreservesBytesAndHash() = runBlocking {
        val source = File(root, "records").apply { writeBytes(records) }
        val image = File(root, "photo").apply { writeBytes(attachment) }
        ProfileArchive.write(archive, source, mapOf(id to image))
        val result = ProfileArchive.read(archive.inputStream(), staging)
        assertArrayEquals(records, result.records.readBytes())
        assertEquals(setOf(id), result.attachments.keys)
        val restored = result.attachments.getValue(id)
        assertArrayEquals(attachment, restored.readBytes())
        assertEquals(hash(attachment), ProfileArchive.digest(restored))
        assertEquals(staging.canonicalFile, restored.canonicalFile.parentFile)
        assertFalse(File(staging, "incoming.zip").exists())
    }

    @Test fun refusesTraversalUnexpectedMembersAndInventoryMismatch() = runBlocking {
        for (name in listOf("../escaped.blob", "/escaped.blob", "attachments/../escaped.blob",
            "attachments\\$id.blob", "attachments/nested/$id.blob", "attachments/", "unlisted")) {
            writeZip(mapOf("records.ndjson" to records, name to attachment),
                manifest(mapOf("records.ndjson" to records)))
            reject(archive.inputStream())
            assertFalse(File(root, "escaped.blob").exists())
        }
        val withAttachment = mapOf("records.ndjson" to records, attachmentName to attachment)
        val withoutAttachment = mapOf("records.ndjson" to records)
        writeZip(withAttachment, manifest(withoutAttachment))
        reject(archive.inputStream())
        writeZip(withoutAttachment, manifest(withAttachment))
        reject(archive.inputStream())
        writeZip(withAttachment, manifest(withAttachment, duplicateEntry = true))
        reject(archive.inputStream())
    }

    @Test fun refusesTruncationTrailingBytesUnknownVersionAndHashMismatch() = runBlocking {
        val payload = mapOf("records.ndjson" to records, attachmentName to attachment)
        writeZip(payload, manifest(payload))
        val original = archive.readBytes()
        reject(ByteArrayInputStream(original.copyOf(original.size - 7)))
        reject(ByteArrayInputStream(original + byteArrayOf(1)))
        val crcOffset = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).getInt(original.size - 6) + 16
        val damaged = original.clone().apply { this[crcOffset] = (this[crcOffset].toInt() xor 1).toByte() }
        reject(ByteArrayInputStream(damaged))
        writeZip(payload, manifest(payload, version = 2))
        reject(archive.inputStream())
        val different = attachment.clone().apply { this[21] = 55 }
        writeZip(payload + (attachmentName to different), manifest(payload))
        reject(archive.inputStream())
    }

    @Test fun refusesTooManyFilesAndAnOversizedAttachment() = runBlocking {
        val payload = mapOf("records.ndjson" to records)
        val entries = (0..2048).associate { index ->
            "attachments/00000000-0000-0000-0000-${index.toString(16).padStart(12, '0')}.blob" to byteArrayOf(1)
        }
        writeZip(payload + entries, manifest(payload))
        reject(archive.inputStream())
        ZipOutputStream(archive.outputStream()).use { zip ->
            fun entry(name: String, body: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body)
                zip.closeEntry()
            }
            entry("records.ndjson", records)
            zip.putNextEntry(ZipEntry(attachmentName))
            val megabyte = ByteArray(1024 * 1024)
            repeat(20) { zip.write(megabyte) }
            zip.write(1)
            zip.closeEntry()
            entry("manifest.json", manifest(payload + (attachmentName to attachment)))
        }
        // The compressed archive is small. The 20 MiB bound is measured on expanded attachments.
        assertTrue(archive.length() < 100_000)
        reject(archive.inputStream())

        // A central-directory size forged to match the inventory cannot bypass bounded extraction.
        val smaller = archive.readBytes()
        val headers = ByteBuffer.wrap(smaller).order(ByteOrder.LITTLE_ENDIAN)
        val recordsCentral = headers.getInt(smaller.size - 6)
        val attachmentCentral = recordsCentral + 46 + headers.getShort(recordsCentral + 28).toInt() +
            headers.getShort(recordsCentral + 30).toInt() + headers.getShort(recordsCentral + 32).toInt()
        headers.putInt(attachmentCentral + 24, attachment.size)
        reject(ByteArrayInputStream(smaller))
    }

    @Test fun interruptedInputAndOversizedOutputLeaveNoStagedFiles() = runBlocking {
        var closed = false
        val failing = object : InputStream() {
            private var read = false
            override fun read(): Int = throw IOException("test stream interrupted")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (read) throw IOException("test stream interrupted")
                read = true
                return 1
            }
            override fun close() { closed = true }
        }
        reject(failing)
        assertTrue(closed)
        val payload = mapOf("records.ndjson" to records)
        writeZip(payload, manifest(payload))
        reject(object : ByteArrayInputStream(archive.readBytes()) {
            override fun close() { throw IOException("test stream closed with an error") }
        })
        archive.delete()
        val source = File(root, "records").apply { writeBytes(records) }
        val oversized = File(root, "oversized")
        java.io.RandomAccessFile(oversized, "rw").use { it.setLength(AttachmentStore.MAX_BYTES + 1) }
        assertTrue(runCatching { ProfileArchive.write(archive, source, mapOf(id to oversized)) }.isFailure)
        assertFalse(archive.exists())
    }

    private suspend fun reject(input: InputStream) {
        assertTrue(runCatching { ProfileArchive.read(input, staging) }.isFailure)
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    private fun writeZip(entries: Map<String, ByteArray>, manifest: ByteArray) {
        ZipOutputStream(archive.outputStream()).use { zip ->
            for ((name, bytes) in entries + ("manifest.json" to manifest)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun manifest(
        entries: Map<String, ByteArray>,
        version: Int = 1,
        duplicateEntry: Boolean = false
    ): ByteArray {
        val list = JSONArray()
        for ((name, bytes) in entries) {
            val entry = JSONObject().put("name", name).put("bytes", bytes.size).put("sha256", hash(bytes))
            list.put(entry)
            if (duplicateEntry) list.put(entry)
        }
        return JSONObject().put("format", "playauto-backup").put("version", version).put("entries", list)
            .toString().toByteArray()
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
