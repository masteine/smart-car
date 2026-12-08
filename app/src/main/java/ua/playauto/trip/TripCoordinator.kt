package ua.playauto

/** Inputs carry elapsed time, never wall time. The caller serializes events and commits effects in order. */
class TripCoordinator(initiallyBlocked: Boolean = false) {
    var phase = Phase.IDLE
        private set
    var projection = Projection.UNKNOWN
        private set
    var blocked = initiallyBlocked
        private set
    var source = ""
        private set
    private var deadline = 0L
    private var first = 0L
    private var last = 0L
    private var cause = ""

    sealed interface Input {
        data class Start(val mode: String) : Input
        data class Project(val state: Projection) : Input
        data class Reading(val pid: Pid, val value: Double) : Input
        data class LinkLost(val reason: String) : Input
        data class Halt(val reason: String) : Input
        data object Tick : Input
    }

    sealed interface Effect {
        data object Connect : Effect
        data class Accept(val reading: Input.Reading, val first: Boolean, val offset: Long) : Effect
        data class Event(val offset: Long, val kind: String, val reason: String) : Effect
        data class End(val reason: String) : Effect
    }

    fun offset(now: Long) = (now - first).coerceAtLeast(0)

    fun step(input: Input, now: Long): List<Effect> = buildList {
        fun end(reason: String) {
            if (phase != Phase.TESTING && (phase != Phase.WAITING || reason == "stop")) {
                blocked = projection != Projection.OFF
            }
            phase = Phase.IDLE
            add(Effect.End(reason))
        }
        fun connect() {
            phase = if (source == "test") Phase.TESTING else Phase.CONNECTING
            if (source != "test") blocked = projection != Projection.OFF
            deadline = now + 45_000
            add(Effect.Connect)
        }
        fun gap(reason: String, detected: Long) {
            phase = Phase.GRACE
            cause = reason
            deadline = detected + 60_000
            add(Effect.Event(offset(last), "gap", reason))
        }
        if (phase == Phase.RECORDING && now - last >= 15_000) gap("silence", last + 15_000)
        if (now >= deadline) when (phase) {
            Phase.WAITING -> end("waiting_timeout")
            Phase.CONNECTING, Phase.TESTING -> end("budget")
            Phase.GRACE -> end(cause)
            else -> Unit
        }
        when (input) {
            is Input.Project -> {
                projection = input.state
                if (projection == Projection.OFF) blocked = false
                if (projection == Projection.ON && phase == Phase.WAITING) {
                    if (blocked) end("blocked") else connect()
                }
                if (source == "auto" && projection != Projection.ON) when (phase) {
                    Phase.CONNECTING -> end("projection")
                    Phase.RECORDING -> gap("projection", now)
                    else -> Unit
                }
            }
            is Input.Start -> if (phase == Phase.IDLE && isEmpty()) {
                source = input.mode
                when {
                    source == "auto" && projection != Projection.ON -> {
                        phase = Phase.WAITING
                        deadline = now + 90_000
                    }
                    source == "auto" && blocked -> add(Effect.End("blocked"))
                    else -> connect()
                }
            }
            is Input.Halt -> if (phase != Phase.IDLE) end(input.reason)
            is Input.LinkLost -> if (phase == Phase.RECORDING) gap(input.reason, now)
            is Input.Reading -> {
                if (!input.value.isFinite() || source == "auto" && projection != Projection.ON) return@buildList
                if (phase == Phase.TESTING) {
                    add(Effect.Accept(input, false, 0))
                    end("test_ok")
                    return@buildList
                }
                val begin = phase == Phase.CONNECTING
                if (begin) first = now
                else if (phase == Phase.GRACE) add(Effect.Event(offset(now), "resume", "restored"))
                else if (phase != Phase.RECORDING) return@buildList
                last = now
                phase = Phase.RECORDING
                if (projection == Projection.ON) blocked = true
                add(Effect.Accept(input, begin, offset(now)))
            }
            Input.Tick -> Unit
        }
    }
}
