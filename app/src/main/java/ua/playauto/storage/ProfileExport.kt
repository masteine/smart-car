package ua.playauto

import android.database.Cursor
import android.util.JsonWriter
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.Writer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext

internal fun profileCsvText(value: String): String {
    val first = value.firstOrNull()
    val visible = value.firstOrNull { !it.isWhitespace() && !it.isISOControl() && it != '\uFEFF' }
    val guarded = first in listOf('\t', '\r', '\n') || visible in listOf('=', '+', '-', '@', '＝', '＋', '－', '＠')
    return "\"" + (if (guarded) "'" else "") + value.replace("\"", "\"\"") + "\""
}

internal object ProfileExport {
    fun write(
        db: SupportSQLiteDatabase, file: File, csv: Boolean, now: Long,
        missingFiles: List<String>, cancellation: CoroutineContext
    ) {
        if (csv) writeCsv(db, file, now, missingFiles, cancellation)
        else file.bufferedWriter(Charsets.UTF_8).use { stream ->
            JsonWriter(stream).use { writer ->
                writer.beginObject()
                writer.name("metadata")
                metadata(writer, db, now, missingFiles)
                writer.name("tables").beginObject()
                for (table in ProfileRecords.tables) {
                    writer.name(table.name).beginArray()
                    db.query(table.select).use { cursor ->
                        while (cursor.moveToNext()) {
                            cancellation.ensureActive()
                            writer.beginObject()
                            table.names.forEachIndexed { index, name ->
                                writer.name(name)
                                ProfileRecords.writeCell(writer, cursor, index)
                            }
                            writer.endObject()
                        }
                    }
                    writer.endArray()
                }
                writer.endObject().endObject()
            }
        }
    }

    private fun writeCsv(
        db: SupportSQLiteDatabase, file: File, now: Long, missingFiles: List<String>, cancellation: CoroutineContext
    ) = ZipOutputStream(file.outputStream().buffered()).use { zip ->
        zip.putNextEntry(ZipEntry("metadata.json"))
        val stream = zip.writer(Charsets.UTF_8)
        JsonWriter(stream).apply { metadata(this, db, now, missingFiles); flush() }
        zip.closeEntry()
        for (table in ProfileRecords.tables) {
            zip.putNextEntry(ZipEntry("${table.name}.csv"))
            stream.write("\uFEFF")
            stream.write(table.names.joinToString(",", transform = ::profileCsvText))
            stream.write("\r\n")
            db.query(table.select).use { cursor ->
                while (cursor.moveToNext()) {
                    cancellation.ensureActive()
                    stream.csvRow(cursor, table.names.indices)
                }
            }
            stream.flush()
            zip.closeEntry()
        }
    }

    private fun Writer.csvRow(cursor: Cursor, columns: IntRange) {
        for (index in columns) {
            if (index != 0) write(",")
            when (cursor.getType(index)) {
                Cursor.FIELD_TYPE_NULL -> Unit
                Cursor.FIELD_TYPE_INTEGER -> write(cursor.getLong(index).toString())
                Cursor.FIELD_TYPE_FLOAT -> write(cursor.getDouble(index).toString())
                Cursor.FIELD_TYPE_STRING -> write(profileCsvText(cursor.getString(index)))
                else -> error("Unexpected field")
            }
        }
        write("\r\n")
    }

    private fun metadata(
        writer: JsonWriter, db: SupportSQLiteDatabase, now: Long, missingFiles: List<String>
    ) = with(writer) {
        beginObject()
        name("format").value("playauto-export")
        name("formatVersion").value(ProfileRecords.VERSION.toLong())
        name("exportedAtUtc").value(now)
        name("reportingZone").value(ProfileRecords.zone(db))
        name("units").beginObject()
        name("*AtUtc").value("Unix milliseconds UTC")
        name("*EpochDay").value("ISO calendar days since 1970-01-01")
        name("*Meters").value("meters")
        name("*Ms").value("milliseconds")
        name("*Minor").value("minor units of the row's ISO 4217 currency")
        name("*PriceMillis*").value("1/1000 of the row currency's major unit per liter")
        name("milliliters").value("milliliters")
        name("consumptionMillilitersPer100Km").value("milliliters per 100 km")
        name("Trip.rpm").value("revolutions per minute")
        name("Trip.speed").value("km/h")
        name("Trip.temp").value("degrees Celsius")
        name("Sample.value").value("see Sample.unit")
        name("Attachment.byteCount").value("bytes")
        name("Attachment.width/height").value("pixels")
        endObject()
        name("currencyMinorDigits").beginObject()
        db.query("""SELECT currency FROM FuelEntry UNION SELECT currency FROM MaintenanceEntry
            UNION SELECT currency FROM MonthlyGoal ORDER BY currency""").use {
            while (it.moveToNext()) name(it.getString(0)).value(Fuel.currencyScale(it.getString(0)).toLong())
        }
        endObject()
        name("completeness").beginObject()
        name("tripInProgress").value(db.query("SELECT 1 FROM Trip WHERE openSlot = 1").use { it.moveToFirst() })
        name("rawSamplesIncluded").value(true)
        name("rawTripEventsIncluded").value(true)
        name("attachmentContentsIncluded").value(false)
        name("missingOrSizeMismatchedAttachments").beginArray()
        missingFiles.forEach { value(it) }
        endArray()
        name("nullValues").value("JSON null or an unquoted empty CSV field")
        name("formulaLikeCsvText").value("Prefixed with an apostrophe; JSON preserves the original text")
        endObject()
        name("counts").beginObject()
        for ((table, count) in ProfileRecords.counts(db)) name(table).value(count)
        endObject()
        endObject()
    }
}
