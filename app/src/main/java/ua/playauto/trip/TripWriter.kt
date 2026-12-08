package ua.playauto

import ua.playauto.TripCoordinator.Effect

/** Shared by the live session and the isolated replay build. */
class TripWriter(private val repo: TripRepository) {
    private var id: Long? = null

    suspend fun apply(effect: Effect, utc: Long, source: String) {
        when (effect) {
            is Effect.Accept -> {
                val (pid, value) = effect.reading
                if (effect.first) id = repo.begin(utc, source, pid, value)
                else id?.let { repo.sample(it, effect.offset, pid, value) }
            }
            is Effect.Event -> id?.let { repo.event(it, effect.offset, effect.kind, effect.reason) }
            is Effect.End -> {
                id?.let { repo.finish(it, effect.reason) }
                id = null
            }
            Effect.Connect -> Unit
        }
    }
}
