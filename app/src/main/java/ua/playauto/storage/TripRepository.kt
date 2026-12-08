package ua.playauto

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

class TripRepository internal constructor(private val db: TripDatabase) {
    constructor(context: Context) : this(
        TripDatabase.builder(context).build()
    )

    private val dao = db.trips()

    suspend fun recover() {
        db.profileTransaction {
            dao.active()?.let { closeTrip(it, "interrupted") }
        }
    }

    suspend fun begin(utc: Long, source: String, pid: Pid, value: Double): Long {
        require(source == "manual" || source == "auto" || (BuildConfig.DEMO && source == "demo"))
        return db.profileTransaction {
            val trip = Trip(startedAtUtc = utc, startSource = source)
            val id = dao.insert(trip)
            append(trip.copy(id = id), 0, pid, value)
            id
        }
    }

    suspend fun sample(id: Long, offset: Long, pid: Pid, value: Double) {
        db.profileTransaction {
            val trip = dao.active()?.takeIf { it.id == id } ?: return@profileTransaction
            append(trip, offset, pid, value)
        }
    }

    // Update cached maxima and sequence with each row to keep history independent of sample volume.
    private suspend fun append(trip: Trip, offset: Long, pid: Pid, value: Double) {
        require(offset >= trip.durationMs)
        require(when (pid) {
            Pid.RPM -> value in 0.0..16383.75
            Pid.SPEED -> value in 0.0..255.0
            Pid.TEMP, Pid.INTAKE_TEMP -> value in -40.0..215.0
            Pid.LOAD, Pid.THROTTLE -> value in 0.0..100.0
            Pid.MAP_PRESSURE -> value in 0.0..255.0
            Pid.TIMING -> value in -64.0..63.5
            Pid.MAF -> value in 0.0..655.35
            Pid.RUN_TIME -> value in 0.0..65535.0
        })
        dao.insert(Sample(trip.id, trip.count, offset, pid.name, value, pid.unit))
        val updated = trip.copy(count = trip.count + 1, durationMs = offset)
        dao.update(when (pid) {
            Pid.RPM -> updated.copy(rpm = maxOf(trip.rpm ?: value, value))
            Pid.SPEED -> updated.copy(speed = maxOf(trip.speed ?: value, value))
            Pid.TEMP -> updated.copy(temp = maxOf(trip.temp ?: value, value))
            else -> updated
        })
    }

    suspend fun event(id: Long, offset: Long, kind: String, reason: String) {
        require(offset >= 0 && (kind == "gap" || kind == "resume" || kind == "error"))
        db.profileTransaction {
            val trip = dao.active()?.takeIf { it.id == id } ?: return@profileTransaction
            dao.insert(TripEvent(id, offset, kind, reason))
            if (kind == "gap") dao.update(trip.copy(gaps = trip.gaps + 1))
        }
    }

    suspend fun finish(id: Long, reason: String) {
        db.profileTransaction {
            dao.active()?.takeIf { it.id == id }?.let { closeTrip(it, reason) }
        }
    }

    private suspend fun closeTrip(trip: Trip, reason: String) {
        dao.insert(TripEvent(trip.id, trip.durationMs, "end", reason))
        dao.update(trip.copy(
            endedAtUtc = trip.startedAtUtc + trip.durationMs,
            status = if (reason == "interrupted") "interrupted" else "completed",
            endReason = reason,
            openSlot = null
        ))
    }

    suspend fun delete(id: Long) = db.profileWrites.write { dao.deleteClosed(id) }
    fun history(): Flow<List<Summary>> = dao.history()
    suspend fun events(id: Long): List<TripEvent> = dao.events(id)

    internal suspend fun metrics(id: Long): TripMetrics? {
        val record = db.withTransaction {
            val trip = dao.closed(id) ?: return@withTransaction null
            Triple(trip, dao.analyticsSamples(id), dao.events(id))
        } ?: return null
        return withContext(Dispatchers.Default) { TripAnalytics.calculate(record.first, record.second, record.third) }
    }

    internal fun closedMetrics(vehicleId: Long = ACTIVE_VEHICLE_ID): Flow<List<TripMetrics>> = flow {
        // Closed trips are immutable within a profile revision.
        var previous = emptyMap<Long, TripMetrics>()
        var revision = -1L
        combine(dao.closedIds(vehicleId).distinctUntilChanged(), db.profileWrites.epoch, ::Pair)
            .collect { (ids, epoch) ->
                if (revision != epoch) previous = emptyMap()
                revision = epoch
                val current = buildMap {
                    for (id in ids) (previous[id] ?: metrics(id))?.let { put(id, it) }
                }
                previous = current
                emit(current.values.toList())
            }
    }

    suspend fun coverage(id: Long, parkingOffsetMs: Long): Pair<Long, Long> {
        require(parkingOffsetMs >= 0)
        if (parkingOffsetMs == 0L) return 0L to 0L
        return dao.occupiedWindows(id, parkingOffsetMs) to (1 + (parkingOffsetMs - 1) / 10_000)
    }
}
