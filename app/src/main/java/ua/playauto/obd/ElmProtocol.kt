package ua.playauto

import java.util.Locale

class ObdFailure(val code: String, val detail: String? = null) : Exception(code)

fun obdLabel(code: String): String = when (code) {
    "permission" -> "Надайте дозвіл на підключення Bluetooth"
    "bluetooth_off" -> "Увімкніть Bluetooth"
    "unpaired" -> "Сполучіть адаптер у налаштуваннях Bluetooth і виберіть його знову"
    "spp" -> "Немає зв’язку Bluetooth Classic SPP. Перевірте адаптер і живлення"
    "ble_connect" -> "Не вдалося підключити BLE-адаптер. Перевірте живлення й від’єднайте Car Scanner"
    "ble_profile" -> "Цей BLE-пристрій не має підтримуваного послідовного профілю ELM327"
    "ble_subscribe" -> "Адаптер не дозволив отримувати відповіді через BLE. Перевірте запит на сполучення"
    "ble_write" -> "Не вдалося передати команду адаптеру через BLE"
    "elm_setup" -> "ELM327 не підтвердив налаштування"
    "link" -> "Зв’язок з ELM327 перервано"
    "timeout" -> "Час очікування відповіді вичерпано"
    "bus_error" -> "Адаптер повідомив про помилку шини ECU. Перевірте запалювання та контакт у роз’ємі OBD"
    "stopped" -> "Адаптер повідомив, що запит перервано"
    "no_data" -> "Немає відповіді ECU. Перевірте запалювання"
    "unsupported" -> "ECU не підтримує жодного з показників застосунку"
    "ecu_missing" -> "Обраний ECU не відповів"
    "ambiguous" -> "Кілька відповідей ECU. Вимір пропущено"
    "malformed" -> "Не вдалося розібрати відповідь адаптера"
    "wrong_pid" -> "Відповідь на інший запит"
    "searching" -> "Пошук протоколу ECU не завершено"
    "empty" -> "Адаптер надіслав порожню відповідь"
    "truncated" -> "Обірвана відповідь"
    else -> "Помилка читання даних"
}

// No raw command entry point. All ECU requests are Mode 01.
internal enum class Command(val wire: String, val payloadSize: Int = 0) {
    RESET("ATZ"), ECHO_OFF("ATE0"), LINES_OFF("ATL0"), SPACES("ATS1"),
    HEADERS("ATH1"), FORMAT("ATCAF1"), PROTOCOL("ATSP0"),
    MAP("0100", 6), RPM("010C", 4), SPEED("010D", 3), TEMP("0105", 3),
    LOAD("0104", 3), MAP_PRESSURE("010B", 3), TIMING("010E", 3), INTAKE_TEMP("010F", 3),
    MAF("0110", 4), THROTTLE("0111", 3), RUN_TIME("011F", 4), ODOMETER("01A6", 6);

    val pidNumber: Int get() = wire.takeLast(2).toInt(16)
}

internal val Pid.command: Command
    get() = when (this) {
        Pid.RPM -> Command.RPM
        Pid.SPEED -> Command.SPEED
        Pid.TEMP -> Command.TEMP
        Pid.LOAD -> Command.LOAD
        Pid.MAP_PRESSURE -> Command.MAP_PRESSURE
        Pid.TIMING -> Command.TIMING
        Pid.INTAKE_TEMP -> Command.INTAKE_TEMP
        Pid.MAF -> Command.MAF
        Pid.THROTTLE -> Command.THROTTLE
        Pid.RUN_TIME -> Command.RUN_TIME
    }

internal fun responseLines(raw: String, command: Command): List<String> {
    val lines = raw.uppercase(Locale.ROOT).lines().map { it.trim() }
        .filter { it.isNotEmpty() && it.replace(" ", "") != command.wire }
    if (lines.isEmpty()) throw ObdFailure("empty")
    val replies = lines.map { it.removePrefix("SEARCHING...").trimStart() }.filter { it.isNotEmpty() }
    if (replies.any { it == "NO DATA" || it == "UNABLE TO CONNECT" }) throw ObdFailure("no_data")
    if (replies.any { it == "CAN ERROR" || it == "BUS ERROR" || it == "BUS INIT: ERROR" }) throw ObdFailure("bus_error")
    if ("STOPPED" in replies) throw ObdFailure("stopped")
    return replies.ifEmpty { throw ObdFailure("searching") }
}

/** One selection per trip, retained across reconnects. Headerless data cannot identify an ECU. */
class EcuSelection {
    internal var source: String? = null
        private set

    internal fun supported(raw: String): Set<Pid> {
        val frames = frames(raw, Command.MAP)
        val candidates = frames.filterKeys { source == null || it == source }
        if (candidates.isEmpty()) throw ObdFailure("ecu_missing")
        // A second ECU may decline the same broadcast that the engine ECU answers.
        val usable = candidates.filterNot { (_, lines) ->
            val reply = lines.singleOrNull() ?: return@filterNot false
            // 7F 01 <reason> is three bytes. With PCI, 03 precedes it and padding may follow.
            (reply.length == 6 && reply.startsWith("7F01")) ||
                (reply.length >= 8 && reply.startsWith("037F01"))
        }.mapValues { (_, lines) ->
            val data = readPayload(lines, Command.MAP)
            Pid.entries.filterTo(linkedSetOf()) { pid ->
                val index = pid.command.pidNumber - 1
                data[index / 8] and (0x80 shr (index % 8)) != 0
            }
        }.filterValues { it.isNotEmpty() }
        if (usable.isEmpty()) throw ObdFailure("unsupported")
        // Keep the ECU that supplied the original gauges when an accessory ECU offers only extras.
        val preferred = usable.filterValues { pids -> pids.any { it in primaryPids } }.ifEmpty { usable }
        val selected = if ("7E8" in preferred) "7E8" else
            preferred.keys.singleOrNull() ?: throw ObdFailure("ambiguous")
        source = selected
        return usable.getValue(selected)
    }

    internal fun value(raw: String, pid: Pid): Double {
        val match = frames(raw, pid.command)[source] ?: throw ObdFailure("ecu_missing")
        val data = readPayload(match, pid.command)
        return when (pid) {
            Pid.RPM -> (data[0] * 256 + data[1]) / 4.0
            Pid.SPEED, Pid.MAP_PRESSURE -> data[0].toDouble()
            Pid.TEMP, Pid.INTAKE_TEMP -> data[0] - 40.0
            Pid.LOAD, Pid.THROTTLE -> data[0] * 100.0 / 255
            Pid.TIMING -> data[0] / 2.0 - 64
            Pid.MAF -> (data[0] * 256 + data[1]) / 100.0
            Pid.RUN_TIME -> (data[0] * 256 + data[1]).toDouble()
        }
    }

    internal fun odometerMeters(raw: String): Long {
        val command = Command.ODOMETER
        val match = frames(raw, command)[source] ?: throw ObdFailure("ecu_missing")
        val tenthsOfKm = readPayload(match, command).fold(0L) { value, byte -> (value shl 8) or byte.toLong() }
        return tenthsOfKm * 100
    }

    // Standard OBD-II single-frame response addresses. ELM can space the 29-bit ID by byte.
    private val frame = Regex("^(7E[89A-F]|18 *DA *F1 *[0-9A-F]{2}) *(?:([1-8]) *)?((?:[0-9A-F]{2} *){1,8})$")

    private fun frames(raw: String, command: Command): Map<String, List<String>> =
        responseLines(raw, command).map { line ->
            val match = frame.matchEntire(line) ?: throw ObdFailure("malformed")
            val bytes = match.groupValues[3].replace(" ", "")
            val dlc = match.groups[2]?.value?.toInt()
            if (dlc != null && bytes.length != 2 * dlc) throw ObdFailure("malformed")
            match.groupValues[1].replace(" ", "") to bytes
        }.groupBy({ it.first }, { it.second })

    private fun readPayload(lines: List<String>, command: Command): List<Int> {
        val line = lines.singleOrNull() ?: throw ObdFailure("ambiguous")
        val bytes = line.chunked(2).map { it.toInt(16) }
        // Some adapters retain the response address after removing the ISO-TP PCI.
        if (bytes[0] == 0x41) {
            if (bytes.size < command.payloadSize) throw ObdFailure("truncated")
            if (bytes.size != command.payloadSize) throw ObdFailure("malformed")
            if (bytes[1] != command.pidNumber) throw ObdFailure("wrong_pid")
            return bytes.drop(2)
        }
        // ISO-TP single-frame length excludes PCI and any trailing CAN padding.
        val length = bytes[0]
        if (length !in 2..7) throw ObdFailure("malformed")
        if (bytes.size <= length) throw ObdFailure("truncated")
        if (bytes[1] != 0x41 || bytes[2] != command.pidNumber) throw ObdFailure("wrong_pid")
        if (length != command.payloadSize) throw ObdFailure("malformed")
        return bytes.subList(3, length + 1)
    }
}
