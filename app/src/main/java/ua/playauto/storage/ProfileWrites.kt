package ua.playauto

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

internal class ProfileChangedException : IllegalStateException("Профіль змінився. Відкрийте запис ще раз.")

internal class ExpectedProfileEpoch(val value: Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ExpectedProfileEpoch>
}

/** All profile mutations acquire this before Room or the attachment lock. */
internal class ProfileWrites {
    private val mutex = Mutex()
    private val revision = MutableStateFlow(0L)
    val epoch = revision.asStateFlow()

    suspend fun <T> write(block: suspend () -> T): T {
        val seen = coroutineContext[ExpectedProfileEpoch]?.value ?: revision.value
        return mutex.withLock {
            if (seen != revision.value) throw ProfileChangedException()
            block()
        }
    }

    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }

    fun restored() { revision.value++ }
}

internal suspend fun <T> TripDatabase.profileTransaction(block: suspend () -> T): T =
    profileWrites.write { withTransaction(block) }

@Entity
internal data class ProfileRevision(@PrimaryKey val id: Int, val revision: Long)

@Dao
internal interface ProfileRevisionDao {
    @Query("SELECT revision FROM ProfileRevision WHERE id = 1")
    suspend fun current(): Long?
}

internal val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE ProfileRevision (id INTEGER NOT NULL PRIMARY KEY, revision INTEGER NOT NULL)")
    }
}
