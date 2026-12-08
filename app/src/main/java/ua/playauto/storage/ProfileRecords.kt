package ua.playauto

import android.database.Cursor
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteStatement
import kotlinx.coroutines.ensureActive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.nio.ByteBuffer
import java.time.ZoneId
import kotlin.coroutines.CoroutineContext

/** Version 1 column order and types. Keep the format stable when the Room schema changes. */
internal object ProfileRecords {
    internal class Table(val name: String, key: String, layout: String, val generated: Boolean = false) {
        val columns = layout.trim().split(Regex("\\s+"))
        val names = columns.map { it.substringBefore(':') }
        val select = "SELECT " + names.joinToString() + " FROM $name ORDER BY $key"
        val insert = "INSERT INTO $name (${names.joinToString()}) VALUES (${names.joinToString { "?" }})"
    }

    val tables = listOf(
        Table("Vehicle", "id", "id name:s zoneId:s"),
        Table("Trip", "id", """id startedAtUtc startSource:s endedAtUtc:? durationMs status:s endReason:s?
            openSlot:? rpm:r? speed:r? temp:r? count gaps vehicleId""", generated = true),
        Table("Sample", "tripId, sequence", "tripId sequence offsetMs pid:s value:r unit:s"),
        Table("TripEvent", "id", "tripId offsetMs kind:s reason:s id", generated = true),
        Table("OdometerReading", "id", "id vehicleId measuredAtUtc meters source:s", generated = true),
        Table("FuelEntry", "id", """id vehicleId measuredAtUtc station:s fuelType:s milliliters nominalPriceMillis
            paidMinor discountMinor currency:s odometerMeters:? odometerReadingId:? fullTank comment:s""", generated = true),
        Table("MaintenanceEntry", "id", """id vehicleId performedEpochDay odometerMeters category:s title:s laborMinor
            currency:s station:s comment:s totalMinor""", generated = true),
        Table("MaintenancePart", "id", "id maintenanceEntryId name:s manufacturer:s costMinor", generated = true),
        Table("ReminderPlan", "id", "id vehicleId title:s dueEpochDay:? dueMeters:? intervalDays:? intervalMeters:? notified", generated = true),
        Table("MonthlyGoal", "vehicleId, monthEpochDay", """vehicleId monthEpochDay currency:s mileageLimitMeters:?
            fuelBudgetMinor:? maintenanceBudgetMinor:? totalBudgetMinor:? consumptionMillilitersPer100Km:? priceMillisPerLiter:?"""),
        Table("Attachment", "id", "id:s sha256:s mimeType:s byteCount width:? height:? createdAtUtc fuelEntryId:? maintenanceEntryId:? draftKind:s")
    )
    private val names = tables.map { it.name }
    private val generated = tables.filter { it.generated }
    private const val TYPE = "playauto-profile"
    const val VERSION = 1
    private const val MAX_LINE_BYTES = 512 * 1024
    private const val MAX_RECORD_BYTES = 128L * 1024 * 1024

    data class Header(val createdAtUtc: Long, val sequences: Map<String, Long>)

    fun counts(db: SupportSQLiteDatabase): Map<String, Long> = tables.associate { table ->
        table.name to db.query("SELECT count(*) FROM ${table.name}").use { it.moveToFirst(); it.getLong(0) }
    }

    fun zone(db: SupportSQLiteDatabase): String =
        db.query("SELECT zoneId FROM Vehicle WHERE id = $ACTIVE_VEHICLE_ID").use {
            require(it.moveToFirst()) { "Архів не містить активного автомобіля." }
            it.getString(0)
        }

    fun isPopulated(db: SupportSQLiteDatabase): Boolean {
        val hasData = tables.filterNot { it.name == "Vehicle" }.joinToString(" OR ") {
            "EXISTS (SELECT 1 FROM ${it.name})"
        }
        return db.query("""SELECT $hasData OR EXISTS (SELECT 1 FROM sqlite_sequence WHERE seq > 0)
            OR EXISTS (SELECT 1 FROM Vehicle WHERE id != ? OR name != ? OR zoneId != ?)""",
            arrayOf(ACTIVE_VEHICLE_ID, DEFAULT_VEHICLE_NAME, ZoneId.systemDefault().id)).use {
            it.moveToFirst()
            it.getInt(0) != 0
        }
    }

    private fun sequences(db: SupportSQLiteDatabase): Map<String, Long> =
        db.query("SELECT name, seq FROM sqlite_sequence ORDER BY name").use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)
                    if (generated.any { it.name == name }) put(name, cursor.getLong(1))
                }
            }
        }

    fun write(db: SupportSQLiteDatabase, file: File, now: Long, cancellation: CoroutineContext) {
        val header = Header(now, sequences(db))
        file.outputStream().buffered().use { output ->
            var total = 0L
            fun line(write: JsonWriter.() -> Unit) {
                val buffer = StringWriter()
                JsonWriter(buffer).use { it.write() }
                val bytes = buffer.toString().toByteArray(Charsets.UTF_8)
                total += bytes.size + 1
                require(bytes.size <= MAX_LINE_BYTES && total <= MAX_RECORD_BYTES) { "Дані профілю перевищують обмеження архіву." }
                output.write(bytes)
                output.write('\n'.code)
            }
            line {
                beginArray()
                value(TYPE)
                value(VERSION.toLong())
                value(header.createdAtUtc)
                beginObject()
                for ((table, seq) in header.sequences) name(table).value(seq)
                endObject()
                endArray()
            }
            for (table in tables) db.query(table.select).use { cursor ->
                while (cursor.moveToNext()) {
                    cancellation.ensureActive()
                    line {
                        beginArray()
                        value(table.name)
                        beginArray()
                        for (index in table.names.indices) writeCell(this, cursor, index)
                        endArray()
                        endArray()
                    }
                }
            }
        }
    }

    /** Parse into a private Room database so constraints, indices and owner triggers apply. */
    fun import(db: SupportSQLiteDatabase, file: File, cancellation: CoroutineContext): Header {
        clear(db)
        return BufferedInputStream(file.inputStream()).use { input ->
            val header = parse(checkNotNull(readLine(input))) { readHeader() }
            var tableIndex = -1
            var insert: SupportSQLiteStatement? = null
            try {
                while (true) {
                    cancellation.ensureActive()
                    val line = readLine(input) ?: break
                    parse(line) {
                        beginArray()
                        val next = names.indexOf(exactString())
                        require(next >= 0 && next >= tableIndex) { "Невідома таблиця або недійсний порядок рядків." }
                        if (next != tableIndex) {
                            insert?.close()
                            tableIndex = next
                            insert = db.compileStatement(tables[next].insert)
                        }
                        val table = tables[tableIndex]
                        val statement = checkNotNull(insert)
                        statement.clearBindings()
                        beginArray()
                        table.columns.forEachIndexed { index, field -> bindCell(statement, index + 1, field) }
                        endArray()
                        endArray()
                        statement.executeInsert()
                    }
                }
            } finally {
                insert?.close()
            }
            validateProfileRows(db, header.sequences, cancellation)
            setSequences(db, header.sequences)
            header
        }
    }

    fun replace(target: SupportSQLiteDatabase, staged: SupportSQLiteDatabase, cancellation: CoroutineContext) {
        clear(target)
        for (table in tables) staged.query(table.select).use { cursor ->
            target.compileStatement(table.insert).use { statement ->
                while (cursor.moveToNext()) {
                    cancellation.ensureActive()
                    for (index in table.names.indices) when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> statement.bindNull(index + 1)
                        Cursor.FIELD_TYPE_INTEGER -> statement.bindLong(index + 1, cursor.getLong(index))
                        Cursor.FIELD_TYPE_FLOAT -> statement.bindDouble(index + 1, cursor.getDouble(index))
                        Cursor.FIELD_TYPE_STRING -> statement.bindString(index + 1, cursor.getString(index))
                        else -> error("Unexpected field")
                    }
                    statement.executeInsert()
                }
            }
        }
        setSequences(target, sequences(staged))
    }

    private fun clear(db: SupportSQLiteDatabase) {
        for (table in tables.asReversed()) db.execSQL("DELETE FROM ${table.name}")
    }

    private fun setSequences(db: SupportSQLiteDatabase, values: Map<String, Long>) {
        for (table in generated) {
            db.execSQL("DELETE FROM sqlite_sequence WHERE name = ?", arrayOf(table.name))
            values[table.name]?.let {
                db.execSQL("INSERT INTO sqlite_sequence (name, seq) VALUES (?, ?)", arrayOf<Any>(table.name, it))
            }
        }
    }

    private fun JsonReader.readHeader(): Header {
        beginArray()
        require(exactString() == TYPE && exactLong() == VERSION.toLong()) { "Непідтримувана версія даних профілю." }
        val created = exactLong()
        require(created > 0)
        beginObject()
        val rows = buildMap<String, Long> {
            while (hasNext()) {
                val table = nextName()
                val sequence = exactLong()
                require(generated.any { it.name == table } && table !in this && sequence in 0 until Long.MAX_VALUE)
                put(table, sequence)
            }
        }
        endObject()
        endArray()
        return Header(created, rows)
    }

    private fun JsonReader.bindCell(statement: SupportSQLiteStatement, index: Int, field: String) {
        if (peek() == JsonToken.NULL) {
            require(field.endsWith('?')) { "Відсутнє обов’язкове поле." }
            nextNull()
            statement.bindNull(index)
            return
        }
        when (field.substringAfter(':', "").trimEnd('?')) {
            "s" -> statement.bindString(index, exactString())
            "r" -> {
                require(peek() == JsonToken.NUMBER)
                val number = nextDouble()
                require(number.isFinite())
                statement.bindDouble(index, number)
            }
            else -> statement.bindLong(index, exactLong())
        }
    }

    private fun JsonReader.exactString(): String {
        require(peek() == JsonToken.STRING)
        return nextString()
    }

    private fun JsonReader.exactLong(): Long {
        require(peek() == JsonToken.NUMBER)
        return requireNotNull(nextString().toLongOrNull())
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            when (val value = input.read()) {
                -1 -> { require(bytes.size() == 0) { "Неповний рядок даних." }; return null }
                10 -> return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                else -> {
                    require(bytes.size() < MAX_LINE_BYTES) { "Рядок архіву завеликий." }
                    bytes.write(value)
                }
            }
        }
    }

    private inline fun <T> parse(line: String, block: JsonReader.() -> T): T =
        JsonReader(StringReader(line)).use {
            val result = it.block()
            require(it.peek() == JsonToken.END_DOCUMENT)
            result
        }

    fun writeCell(writer: JsonWriter, cursor: Cursor, index: Int) {
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> writer.nullValue()
            Cursor.FIELD_TYPE_INTEGER -> writer.value(cursor.getLong(index))
            Cursor.FIELD_TYPE_FLOAT -> writer.value(cursor.getDouble(index))
            Cursor.FIELD_TYPE_STRING -> writer.value(cursor.getString(index))
            else -> error("Unexpected field")
        }
    }
}
