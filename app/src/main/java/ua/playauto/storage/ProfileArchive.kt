package ua.playauto

import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

internal data class ArchiveContents(val records: File, val attachments: Map<String, File>)

internal object ProfileArchive {
    private const val FORMAT = "playauto-backup"
    private const val VERSION = 1
    private const val MANIFEST = "manifest.json"
    private const val RECORDS = "records.ndjson"
    private const val MAX_ATTACHMENTS = 2_048
    private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
    private const val MAX_RECORD_BYTES = 128L * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 512L * 1024
    private const val ZIP_END_BYTES = 22
    private const val ZIP_END_SIGNATURE = 0x06054b50
    private val shaPattern = Regex("[a-f0-9]{64}")
    private val uuidPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

    private data class Entry(val bytes: Long, val sha256: String)
    private data class Copied(val bytes: Long, val sha256: String, val crc: Long)

    private fun attachmentName(id: String): String {
        require(validId(id)) { "Некоректний ідентифікатор вкладення." }
        return "attachments/$id.blob"
    }

    private fun validId(id: String): Boolean = uuidPattern.matches(id)

    private fun attachmentId(name: String): String? =
        if (name.startsWith("attachments/") && name.endsWith(".blob"))
            name.removePrefix("attachments/").removeSuffix(".blob").takeIf(::validId)
        else null

    private fun payloadLimit(name: String): Long = when {
        name == RECORDS -> MAX_RECORD_BYTES
        attachmentId(name) != null -> AttachmentStore.MAX_BYTES
        else -> throw IOException("Архів містить недозволений шлях.")
    }

    /** All files here are private. The caller publishes the completed ZIP to the document provider. */
    suspend fun write(output: File, records: File, attachments: Map<String, File>) = withContext(Dispatchers.IO) {
        require(attachments.size <= MAX_ATTACHMENTS) { "Архів перевищує обмеження кількості вкладень." }
        val files = linkedMapOf(RECORDS to records)
        attachments.toSortedMap().forEach { (id, file) -> files[attachmentName(id)] = file }
        val entries = JSONArray()
        var total = 0L
        var complete = false
        try {
            output.outputStream().use { raw ->
                ZipOutputStream(BoundedOutput(raw, MAX_TOTAL_BYTES).buffered()).use { archive ->
                    for ((name, file) in files) {
                        val limit = minOf(payloadLimit(name), MAX_TOTAL_BYTES - total)
                        require(file.isFile && file.length() in 1..limit) {
                            "Дані резервної копії відсутні або перевищують допустимий розмір."
                        }
                        archive.putNextEntry(ZipEntry(name))
                        val actual = file.inputStream().buffered().use { copy(it, archive, limit) }
                        archive.closeEntry()
                        require(actual.bytes in 1..limit) { "Дані резервної копії порожні." }
                        total += actual.bytes
                        entries.put(JSONObject().put("name", name).put("bytes", actual.bytes).put("sha256", actual.sha256))
                    }
                    val manifest = JSONObject().put("format", FORMAT).put("version", VERSION).put("entries", entries)
                        .toString().toByteArray(Charsets.UTF_8)
                    require(manifest.size.toLong() in 1..minOf(MAX_MANIFEST_BYTES, MAX_TOTAL_BYTES - total)) {
                        "Архів перевищує допустимий розмір."
                    }
                    archive.putNextEntry(ZipEntry(MANIFEST))
                    archive.write(manifest)
                    archive.closeEntry()
                    archive.finish()
                    archive.flush()
                    raw.fd.sync()
                }
            }
            complete = true
        } finally {
            if (!complete) output.delete()
        }
    }

    /** Read into the caller's empty, private staging directory and validate before returning any payload. */
    suspend fun read(input: InputStream, staging: File): ArchiveContents = withContext(Dispatchers.IO) {
        val incoming = File(staging, "incoming.zip")
        var ownsStage = false
        var complete = false
        try {
            input.use { source ->
                require((staging.isDirectory || staging.mkdirs()) && staging.list()?.isEmpty() == true) {
                    "Не вдалося підготувати порожнє сховище для перевірки архіву."
                }
                ownsStage = true
                incoming.outputStream().use { raw ->
                    copy(source, raw, MAX_TOTAL_BYTES)
                    raw.fd.sync()
                }
            }
            val count = checkZipEnd(incoming)
            val files = ZipFile(incoming).use { archive ->
                val index = centralEntries(archive, count)
                val manifest = index.getValue(MANIFEST)
                val (expected, manifestHash) = archive.getInputStream(manifest).use { stream ->
                    val bytes = ByteArrayOutputStream()
                    val actual = copy(stream, bytes, manifest.size)
                    require(actual.bytes == manifest.size && actual.crc == manifest.crc) {
                        "Опис архіву пошкоджено."
                    }
                    parseManifest(bytes.toByteArray()) to actual.sha256
                }
                require(index.keys == expected.keys + MANIFEST) { "Вміст архіву не відповідає його опису." }
                require(expected.values.sumOf { it.bytes } <= MAX_TOTAL_BYTES - manifest.size) {
                    "Розпакований архів перевищує допустимий розмір."
                }
                unpack(incoming, staging, index, expected + (MANIFEST to Entry(manifest.size, manifestHash)))
            }
            complete = true
            files
        } finally {
            if (ownsStage) {
                incoming.delete()
                if (!complete) staging.listFiles().orEmpty().forEach { it.delete() }
            }
        }
    }

    private suspend fun unpack(
        incoming: File,
        staging: File,
        index: Map<String, ZipEntry>,
        expected: Map<String, Entry>
    ): ArchiveContents {
        val records = File(staging, RECORDS)
        val attachments = linkedMapOf<String, File>()
        val seen = mutableSetOf<String>()
        ZipInputStream(incoming.inputStream().buffered()).use { local ->
            while (true) {
                coroutineContext.ensureActive()
                val item = local.nextEntry ?: break
                val name = item.name
                val central = index[name]
                require(central != null && !item.isDirectory && seen.add(name) && item.method == central.method) {
                    "Структуру архіву пошкоджено."
                }
                val description = expected.getValue(name)
                val target = when (name) {
                    MANIFEST -> null
                    RECORDS -> records
                    else -> {
                        val id = checkNotNull(attachmentId(name))
                        File(staging, "$id.blob").also { attachments[id] = it }
                    }
                }
                val size = description.bytes
                require(central.size == size && (item.size < 0 || item.size == size) &&
                    (item.compressedSize < 0 || item.compressedSize == central.compressedSize)) {
                    "Розмір файла в архіві відрізняється від опису."
                }
                val actual = if (target == null) copy(local, null, size) else target.outputStream().use { raw ->
                    val result = copy(local, raw, size)
                    raw.fd.sync()
                    result
                }
                local.closeEntry()
                require(actual.bytes == size && actual.crc == central.crc && actual.sha256 == description.sha256 &&
                    (item.compressedSize < 0 || item.compressedSize == central.compressedSize)) {
                    "Контрольна сума або розмір файла в архіві не збігаються."
                }
            }
        }
        require(seen == index.keys) { "В архіві бракує файлів." }
        return ArchiveContents(records, attachments)
    }

    private fun centralEntries(archive: ZipFile, count: Int): Map<String, ZipEntry> {
        val index = linkedMapOf<String, ZipEntry>()
        for (entry in archive.entries()) {
            val limit = if (entry.name == MANIFEST) MAX_MANIFEST_BYTES else payloadLimit(entry.name)
            require(!entry.isDirectory && entry.size in 1..limit && entry.crc >= 0 &&
                entry.compressedSize in 1..MAX_TOTAL_BYTES &&
                (entry.method == ZipEntry.DEFLATED || entry.method == ZipEntry.STORED) &&
                index.put(entry.name, entry) == null &&
                index.size <= count) { "Структуру архіву пошкоджено або перевищено допустимий розмір." }
        }
        require(index.size == count && RECORDS in index && MANIFEST in index) {
            "В архіві бракує обов’язкових файлів."
        }
        return index
    }

    // Version 1 has a single central directory, no ZIP64 records and no ZIP comment.
    // Verify the exact end marker before opening ZipFile, which would otherwise accept trailing bytes.
    private fun checkZipEnd(file: File): Int = RandomAccessFile(file, "r").use { zip ->
        require(zip.length() >= ZIP_END_BYTES) { "Архів обрізано." }
        zip.seek(zip.length() - ZIP_END_BYTES)
        val signature = Integer.reverseBytes(zip.readInt())
        val disk = java.lang.Short.reverseBytes(zip.readShort()).toInt() and 0xffff
        val startDisk = java.lang.Short.reverseBytes(zip.readShort()).toInt() and 0xffff
        val onDisk = java.lang.Short.reverseBytes(zip.readShort()).toInt() and 0xffff
        val count = java.lang.Short.reverseBytes(zip.readShort()).toInt() and 0xffff
        val size = Integer.reverseBytes(zip.readInt()).toLong() and 0xffffffffL
        val offset = Integer.reverseBytes(zip.readInt()).toLong() and 0xffffffffL
        require(signature == ZIP_END_SIGNATURE && disk == 0 && startDisk == 0 && onDisk == count &&
            count in 2..MAX_ATTACHMENTS + 2 && size in 46L * count..MAX_MANIFEST_BYTES && offset > 0 &&
            offset + size == zip.length() - ZIP_END_BYTES && zip.readShort() == 0.toShort()) {
            "Архів обрізано або пошкоджено."
        }
        count
    }

    private fun parseManifest(bytes: ByteArray): Map<String, Entry> {
        JsonReader(bytes.inputStream().reader(Charsets.UTF_8)).use { reader ->
            var format: String? = null
            var version: Long? = null
            var entries: Map<String, Entry>? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "format" -> {
                        require(format == null)
                        format = reader.string()
                    }
                    "version" -> {
                        require(version == null)
                        version = reader.integer()
                    }
                    "entries" -> {
                        require(entries == null)
                        entries = reader.entries()
                    }
                    else -> throw IOException("Невідоме поле в описі архіву.")
                }
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT && format == FORMAT && version == VERSION.toLong()) {
                "Ця версія резервної копії PlayAuto не підтримується."
            }
            return requireNotNull(entries).also { require(RECORDS in it) { "В архіві бракує записів." } }
        }
    }

    private fun JsonReader.entries(): Map<String, Entry> {
        val entries = linkedMapOf<String, Entry>()
        beginArray()
        while (hasNext()) {
            require(entries.size < MAX_ATTACHMENTS + 1) { "Архів перевищує обмеження кількості вкладень." }
            var name: String? = null
            var bytes: Long? = null
            var sha256: String? = null
            beginObject()
            while (hasNext()) {
                when (nextName()) {
                    "name" -> {
                        require(name == null)
                        name = string()
                    }
                    "bytes" -> {
                        require(bytes == null)
                        bytes = integer()
                    }
                    "sha256" -> {
                        require(sha256 == null)
                        sha256 = string()
                    }
                    else -> throw IOException("Невідоме поле в описі файла.")
                }
            }
            endObject()
            val path = requireNotNull(name)
            val size = requireNotNull(bytes)
            val hash = requireNotNull(sha256)
            require(size in 1..payloadLimit(path) && shaPattern.matches(hash) &&
                entries.put(path, Entry(size, hash)) == null) { "Некоректний опис файла в архіві." }
        }
        endArray()
        return entries
    }

    private fun JsonReader.string(): String {
        require(peek() == JsonToken.STRING) { "Некоректний опис архіву." }
        return nextString()
    }

    private fun JsonReader.integer(): Long {
        require(peek() == JsonToken.NUMBER) { "Некоректне число в описі архіву." }
        return nextString().toLongOrNull() ?: throw IOException("Некоректне число в описі архіву.")
    }

    suspend fun digest(file: File): String = withContext(Dispatchers.IO) {
        file.inputStream().buffered().use { copy(it, null, MAX_TOTAL_BYTES).sha256 }
    }

    private suspend fun copy(input: InputStream, output: OutputStream?, limit: Long): Copied {
        val sha256 = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            coroutineContext.ensureActive()
            val size = input.read(buffer)
            if (size < 0) break
            if (size == 0) throw IOException("Не вдалося прочитати архів.")
            count += size
            require(count <= limit) { "Архів або файл у ньому перевищує допустимий розмір." }
            sha256.update(buffer, 0, size)
            crc.update(buffer, 0, size)
            output?.write(buffer, 0, size)
        }
        return Copied(count, sha256.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }, crc.value)
    }

    private class BoundedOutput(private val output: OutputStream, private val limit: Long) : OutputStream() {
        private var count = 0L

        override fun write(value: Int) {
            checkSize(1)
            output.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            checkSize(length)
            output.write(buffer, offset, length)
        }

        private fun checkSize(length: Int) {
            count += length
            require(count <= limit) { "Архів перевищує допустимий розмір." }
        }

        override fun flush() = output.flush()
        override fun close() = output.close()
    }
}
