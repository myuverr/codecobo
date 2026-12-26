// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import androidx.room.*
import androidx.room.migration.AutoMigrationSpec
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcQuality
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@Entity(tableName = "profiles")
internal data class StoredProfile(
    @PrimaryKey val address: String,
    val name: String, val codecName: String,
    val extended: Boolean, val codecId: Long,
    val rate: Int, val bits: Int, val channel: Int, val quality: Long?,
    val enabled: Boolean, val revision: Long,
) {
    fun profile(): DeviceProfile? {
        val id = if (extended) CodecId.Extended(codecId) else {
            val type = codecId.toInt()
            if (type.toLong() != codecId) return null
            CodecId.Legacy(type)
        }
        val policy = quality?.takeIf { LdacQuality.supports(id) }?.let(LdacQuality::decode)
        val bitrate = if (quality != null && policy == null) decodeBitrate(id, quality) ?: return null else null
        val request = CodecRequest(id, rate, bits, channel, ldacPolicy = policy, lhdcQuality = bitrate)
        if (normalizeBluetoothAddress(address) != address || revision <= 0 || !CodecRules.sane(request)) return null
        return DeviceProfile(address, name, codecName, request, enabled, revision)
    }

    companion object {
        // Older stacks may only identify LHDC from the system name. Store the confirmed
        // version alongside the command word; a saved display label is not a restore input.
        private const val STORED_V34 = 0x10000L
        private const val STORED_V5 = 0x20000L
        private const val WORD_MASK = 0xFFFFL

        private fun decodeBitrate(id: CodecId, value: Long): LhdcQuality? {
            val known = LhdcCodec.fromId(id)
            val word = value and WORD_MASK
            val version = when (value xor word) {
                0L -> known
                STORED_V34 -> LhdcCodec.V34.takeIf { known == null }
                STORED_V5 -> LhdcCodec.V5.takeIf { known == null }
                else -> null
            } ?: return null
            return version.decode(word)?.takeIf { it.encodedWord() == word }
        }

        fun storedBitrate(id: CodecId, bitrate: LhdcQuality): Long? {
            val word = bitrate.encodedWord() ?: return null
            if (LhdcCodec.fromId(id) != null) return word
            return word or if (bitrate.codec == LhdcCodec.V34) STORED_V34 else STORED_V5
        }

        fun from(address: String, name: String, codecName: String, target: CodecRequest,
            enabled: Boolean, revision: Long): StoredProfile? {
            val value = target.lhdcQuality?.let { storedBitrate(target.id, it) ?: return null }
                ?: target.ldacPolicy?.code
            return StoredProfile(address, name, codecName, target.id is CodecId.Extended, target.id.rawValue,
                target.sampleRate, target.bitsPerSample, target.channelMode, value, enabled, revision)
        }
    }
}

@Entity(tableName = "sessions")
internal data class StoredSession(
    @PrimaryKey val address: String,
    val connected: Boolean, val generation: Long, val attempted: Long = 0,
) {
    fun connectedIn(generation: Long): Boolean = connected && this.generation == generation

    fun pending(revision: Long): Boolean = connected && attempted != revision

    fun handled(revision: Long): StoredSession = copy(attempted = revision)
}

@Entity(tableName = "restore_state")
internal data class RestoreState(
    @PrimaryKey val id: Int = 1,
    val paused: Boolean = false,
    val revision: Long = 0,
    val generation: Long = 0,
)

internal data class ProfileDiagnosticRow(
    @Embedded val stored: StoredProfile,
    @Embedded(prefix = "session_") val session: StoredSession?,
)

@Dao
internal interface ProfileDao {
    @Query("SELECT * FROM profiles WHERE address = :address") fun profile(address: String): StoredProfile?
    @Query("SELECT * FROM profiles ORDER BY address") fun profiles(): List<StoredProfile>
    @Query("SELECT * FROM profiles WHERE enabled != 0") fun enabledProfiles(): List<StoredProfile>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(profile: StoredProfile)
    @Query("DELETE FROM profiles WHERE address = :address AND revision = :revision")
    fun deleteProfile(address: String, revision: Long): Int
    @Query("SELECT * FROM restore_state WHERE id = 1") fun state(): RestoreState?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(state: RestoreState)
    @Query("SELECT * FROM sessions WHERE address = :address") fun session(address: String): StoredSession?
    @Query("SELECT * FROM sessions WHERE connected != 0") fun connectedSessions(): List<StoredSession>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(session: StoredSession)
    @Query("DELETE FROM sessions WHERE address = :address") fun deleteSession(address: String)
    @Query("DELETE FROM sessions") fun deleteSessions()
    @Query("""
        SELECT p.*, s.address AS session_address, s.connected AS session_connected,
            s.generation AS session_generation, s.attempted AS session_attempted
        FROM profiles AS p
        LEFT JOIN sessions AS s ON p.address = s.address
        ORDER BY p.address
    """)
    fun diagnosticRows(): List<ProfileDiagnosticRow>
}

@Database(
    entities = [StoredProfile::class, StoredSession::class, RestoreState::class],
    version = 3,
    autoMigrations = [AutoMigration(from = 2, to = 3, spec = ProfileDatabase.RemoveLegacyDiagnostics::class)],
)
internal abstract class ProfileDatabase : RoomDatabase() {
    abstract fun profiles(): ProfileDao

    @DeleteTable(tableName = "restore_results")
    @DeleteColumn(tableName = "restore_state", columnName = "backgroundError")
    class RemoveLegacyDiagnostics : AutoMigrationSpec
}

/** Immutable committed facts; the observable holder belongs to ProfilePersistence. */
data class ProfileFacts(val profiles: List<DeviceProfile>, val paused: Boolean) {
    fun profile(address: String?): DeviceProfile? = profiles.firstOrNull { it.address == address }

    internal fun restoreCurrent(address: String, revision: Long): Boolean =
        restoreProfileCurrent(paused, profile(address), revision)
}

internal data class ProfileObservation(val facts: ProfileFacts? = null, val readFailed: Boolean = false)

internal fun ProfileDao.readFacts(): ProfileFacts {
    val profiles = java.util.List.copyOf(profiles().mapNotNull(StoredProfile::profile))
    return ProfileFacts(profiles, checkNotNull(state()).paused)
}

internal class ProfilePersistence private constructor(private val context: Context) {
    private var database: ProfileDatabase? = null
    private val committed = MutableStateFlow(ProfileObservation())
    private val observations = committed.asStateFlow()
    val publishedFacts get() = committed.value.facts

    private fun database(): ProfileDatabase {
        database?.let { return it }
        val opened = Room.databaseBuilder<ProfileDatabase>(context, "profiles.db")
            .fallbackToDestructiveMigrationFrom(true, 1)
            .build()
        try {
            opened.runInTransaction {
                val dao = opened.profiles()
                if (dao.state() == null) dao.put(RestoreState())
            }
        } catch (error: RuntimeException) {
            opened.close()
            throw error
        }
        database = opened
        return opened
    }

    fun facts(): StateFlow<ProfileObservation> {
        if (committed.value.facts != null) return observations
        val accepted = execute {
            // A previous queued operation may already have published the first snapshot.
            if (committed.value.facts != null) return@execute
            try {
                access { }
            } catch (error: RuntimeException) {
                reportReadFailure()
                throw error
            }
        }
        if (!accepted) reportReadFailure()
        return observations
    }

    private fun publishFacts(facts: ProfileFacts) {
        val first = committed.value.facts == null
        committed.value = ProfileObservation(facts)
        // Registration never waits for Room. Reconcile once its previously unknown demand is readable.
        if (first) DevicePresence.sync(context)
    }

    private fun reportReadFailure() {
        committed.update { if (it.facts == null) ProfileObservation(readFailed = true) else it }
    }

    fun <T> access(changed: Boolean = false, action: (ProfileDao) -> T): T = transact { dao, needsFacts ->
        val value = action(dao)
        value to if (changed || needsFacts) dao.readFacts() else null
    }

    fun <T> transact(action: (dao: ProfileDao, needsFacts: Boolean) -> Pair<T, ProfileFacts?>): T {
        val work = Callable {
            val db = database()
            val (result, snapshot) = db.runInTransaction(Callable {
                action(db.profiles(), committed.value.facts == null)
            })
            // Publish on the transaction queue, after commit and before reporting completion.
            snapshot?.let(::publishFacts)
            result
        }
        if (Thread.currentThread() === ioThread) return work.call()
        val future = io.submit(work)
        try {
            return future.get()
        } catch (error: InterruptedException) {
            future.cancel(false)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Profile operation interrupted", error)
        } catch (error: ExecutionException) {
            throw (error.cause as? RuntimeException ?: IllegalStateException("Profile operation failed", error.cause))
        }
    }

    fun execute(action: () -> Unit): Boolean {
        val task = Runnable {
            try { action() }
            catch (error: RuntimeException) {
                RestoreTrace.failure(context, "", "profile_storage", "storage.operation_failed", error)
            }
        }
        return try {
            if (Thread.currentThread() === ioThread) task.run() else io.execute(task)
            true
        } catch (error: RejectedExecutionException) {
            RestoreTrace.failure(context, "", "profile_storage", "storage.queue_full", error)
            false
        }
    }

    companion object {
        @Volatile private var ioThread: Thread? = null
        private val io = ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(128),
            { task -> Thread(task, "profiles-io").apply { isDaemon = true; ioThread = this } },
        )
        @android.annotation.SuppressLint("StaticFieldLeak") // Only applicationContext is retained, never an Activity.
        private var current: ProfilePersistence? = null

        @Synchronized
        fun get(context: Context): ProfilePersistence {
            return current ?: ProfilePersistence(context.applicationContext).also { current = it }
        }
    }
}
