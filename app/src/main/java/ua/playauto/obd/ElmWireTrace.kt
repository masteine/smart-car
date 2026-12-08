package ua.playauto

// The capture grows with the actual reply and is bounded by the prompt reader's limit.
internal class ElmWireTrace(private val command: Command) {
    private val prefix = StringBuilder()
    private var count = 0

    fun append(byte: Int) {
        if (byte < 0) return
        count++
        if (prefix.length < 4096) prefix.append(byte.toChar())
    }

    fun render(): String = buildString {
        append("bytes=").append(count).append(" wire=")
        var start = 0
        for (index in prefix.indices) {
            val c = prefix[index]
            if ((c.code in 32..126 && c != '>') || c == '\t') continue
            append(safeLine(prefix.substring(start, index)))
            append(when (c) {
                '\u0000' -> "\\0"
                '\r' -> "\\r"
                '\n' -> "\\n"
                '>' -> ">"
                else -> "\\x" + c.code.toString(16).uppercase().padStart(2, '0')
            })
            start = index + 1
        }
        append(safeLine(prefix.substring(start)))
        if (count > prefix.length) append("…")
    }

    private fun safeLine(line: String): String {
        if (line.isEmpty()) return ""
        val normalized = line.trim().uppercase().replace('\t', ' ')
        val data = normalized.removePrefix("SEARCHING...").trimStart()
        if (normalized.isBlank() || normalized in statuses || banner.matches(normalized) ||
            normalized.replace(" ", "") == command.wire ||
            (command.payloadSize > 0 && data.length <= 96 && (canReply.matches(data) || headerlessReply.matches(data)))
        ) return line.replace("\t", "\\t")
        val address = if (command.payloadSize > 0) canAddress.find(data) else null
        val tail = if (address == null) data else data.substring(address.value.length).trimStart()
        val fields = tail.split(spaces).filter { it.isNotEmpty() }
        var shown = 0
        if (address != null) {
            if (fields.getOrNull(shown) in dlc) shown++
            if (fields.getOrNull(shown) in pci) shown++
            if (fields.getOrNull(shown) == "41") {
                shown++
                if (fields.getOrNull(shown) == command.wire.takeLast(2)) {
                    shown++
                    val end = shown + command.payloadSize - 2
                    while (shown < end && fields.getOrNull(shown)?.matches(byte) == true) shown++
                }
            }
        }
        return buildString {
            if (address != null) append(address.value)
            fields.take(shown).forEach { append(' ').append(it) }
            if (shown < fields.size) {
                if (isNotEmpty()) append(' ')
                append("[masked ")
                append(fields.drop(shown).take(12).joinToString(" ") {
                    val type = if (it.all { c -> c in "0123456789ABCDEF" }) "hex" else "text"
                    "$type(${it.length})"
                })
                if (fields.size - shown > 12) append(" …")
                append(']')
            }
        }
    }

    private companion object {
        val statuses = setOf("OK", "?", "SEARCHING...", "NO DATA", "UNABLE TO CONNECT",
            "BUS INIT: ERROR", "BUS ERROR", "CAN ERROR", "STOPPED", "BUFFER FULL", "DATA ERROR")
        val banner = Regex("""ELM327 V?\d{1,2}\.\d{1,2}[A-Z]?""")
        // Limit both address and payload. Arbitrary hex strings, identifiers and Mode 09
        // (vehicle information) are never eligible simply because they look hexadecimal.
        const val ADDRESS = "(?:7E[89A-F]|18 *DA *F1 *[0-9A-F]{2})"
        const val DATA_BYTE = "[0-9A-F]{2}"
        fun positiveReply(space: String): String {
            val payloads = Command.entries.filter { it.payloadSize > 0 }.joinToString("|") { command ->
                "${command.wire.takeLast(2)}(?:$space$DATA_BYTE){${command.payloadSize - 2}}"
            }
            return "41$space(?:$payloads)"
        }
        val canReply = Regex("$ADDRESS *(?:[1-8] *)?(?:0[2-7] *)?" +
            "(?:${positiveReply(" *")}|7F *01 *$DATA_BYTE)(?: *(?:00|55|AA|CC|FF)){0,5}")
        val headerlessReply = Regex(positiveReply(" +"))
        val canAddress = Regex("^$ADDRESS")
        val spaces = Regex(" +")
        val dlc = (1..8).map { it.toString() }.toSet()
        val pci = (2..7).map { "0$it" }.toSet()
        val byte = Regex("[0-9A-F]{2}")
    }
}
