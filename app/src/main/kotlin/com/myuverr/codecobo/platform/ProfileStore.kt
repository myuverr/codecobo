// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.v5Tag
import com.myuverr.codecobo.core.withLhdcTag
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.function.BooleanSupplier

/** Synchronous operations belong on workers; UI consumes facts() and never waits for database I/O. */
class ProfileStore(context: Context) {
    private val persistence = ProfilePersistence.get(context)
    internal fun facts() = persistence.facts()
    fun presenceFacts(): ProfileFacts? = facts().value.facts
    fun execute(action: Runnable): Boolean = persistence.execute { action.run() }

    fun get(value: String?): DeviceProfile? {
        val address = address(value) ?: return null
        return persistence.access { it.profile(address)?.profile() }
    }

    fun list(): List<DeviceProfile> = persistence.access { it.decodedProfiles() }
    fun paused(): Boolean = persistence.access { checkNotNull(it.state()).paused }
    fun active(): Boolean = persistence.access { dao ->
        !checkNotNull(dao.state()).paused && dao.enabledProfiles().any { it.profile() != null }
    }

    internal fun activeFor(value: String?): Boolean {
        val address = address(value) ?: return false
        return persistence.access { dao ->
            !checkNotNull(dao.state()).paused && dao.profile(address)?.profile()?.enabled == true
        }
    }

    internal fun commitVerified(
        value: String,
        name: String,
        codecName: String,
        target: CodecRequest,
        eligible: BooleanSupplier,
    ): Boolean {
        val address = address(value) ?: return false
        return persistence.access(changed = true) { dao ->
            if (!eligible.asBoolean) return@access false
            val stored = dao.profile(address)
            val previous = stored?.profile()
            val next = StoredProfile.from(address, name, codecName, target, enabled = true, revision = 0)
                ?: return@access false
            val revision = if (previous?.enabled == true && CodecRules.sameSavedTarget(previous.request, target)) {
                if (next.quality != stored.quality) dao.put(stored.copy(quality = next.quality))
                previous.revision
            } else {
                val state = checkNotNull(dao.state())
                val nextRevision = Math.addExact(state.revision, 1)
                dao.put(next.copy(revision = nextRevision))
                dao.put(state.copy(revision = nextRevision))
                nextRevision
            }
            dao.markConnectionHandled(address, revision)
            if (!eligible.asBoolean) throw CancellationException("Profile request expired")
            true
        }
    }

    internal fun setEnabled(value: String, enabled: Boolean, eligible: BooleanSupplier): Boolean {
        val address = address(value) ?: return false
        return persistence.access(changed = true) { dao ->
            if (!eligible.asBoolean) return@access false
            val previous = dao.profile(address) ?: return@access false
            if (previous.profile() == null) return@access false
            if (previous.enabled != enabled) {
                val state = checkNotNull(dao.state())
                val revision = Math.addExact(state.revision, 1)
                dao.put(previous.copy(enabled = enabled, revision = revision))
                if (enabled) dao.markConnectionHandled(address, revision)
                dao.put(state.copy(revision = revision))
            }
            if (!eligible.asBoolean) throw CancellationException("Profile request expired")
            true
        }
    }

    // Saving or enabling a profile is not a new connection. It settles that revision on this connection.
    private fun ProfileDao.markConnectionHandled(address: String, revision: Long) {
        session(address)?.takeIf { it.pending(revision) }?.let { put(it.handled(revision)) }
    }

    fun remove(value: String?, revision: Long): Boolean {
        val address = address(value) ?: return false
        return persistence.access(changed = true) { dao ->
            if (dao.deleteProfile(address, revision) == 0) return@access false
            dao.deleteSession(address)
            dao.deleteResult(address)
            true
        }
    }

    fun setPaused(value: Boolean) {
        persistence.access(changed = true) { dao ->
            val state = checkNotNull(dao.state())
            if (state.paused != value) dao.put(state.copy(paused = value))
        }
    }

    fun connection(value: String?, connected: Boolean, eligible: BooleanSupplier = BooleanSupplier { true }): Long =
        recordConnection(value, connected, eligible).session

    internal data class ConnectionRecord(val session: Long, val changed: Boolean)

    internal fun recordConnection(value: String?, connected: Boolean, eligible: BooleanSupplier): ConnectionRecord {
        val address = address(value) ?: return ConnectionRecord(0, false)
        return persistence.access { dao ->
            val previous = dao.session(address)
            if (previous?.connected == connected && previous.generation > 0)
                return@access ConnectionRecord(previous.generation, false)
            val state = checkNotNull(dao.state())
            val generation = Math.addExact(state.generation, 1)
            if (!eligible.asBoolean) return@access ConnectionRecord(0, false)
            dao.put(StoredSession(address, connected, generation))
            dao.put(state.copy(generation = generation))
            ConnectionRecord(generation, true)
        }
    }

    fun pendingRestoreSession(value: String?): Long {
        val address = address(value) ?: return 0
        return persistence.access { dao ->
            if (checkNotNull(dao.state()).paused) return@access 0
            val profile = dao.profile(address) ?: return@access 0
            pendingSession(profile, dao.session(address))
        }
    }

    fun hasPendingRestore(): Boolean = persistence.access { dao ->
        if (checkNotNull(dao.state()).paused) return@access false
        val sessions = dao.connectedSessions().associateBy(StoredSession::address)
        sessions.isNotEmpty() && dao.enabledProfiles().any { pendingSession(it, sessions[it.address]) != 0L }
    }

    fun resetConnections() { persistence.access { it.deleteSessions() } }

    fun current(value: String?, generation: Long, revision: Long): Boolean {
        val address = address(value) ?: return false
        return persistence.access { dao ->
            dao.currentSession(dao.profile(address)?.profile(), generation, revision) != null
        }
    }

    internal fun pendingRestore(value: String, generation: Long, revision: Long): Boolean {
        val address = address(value) ?: return false
        return persistence.access { dao ->
            dao.currentSession(dao.profile(address)?.profile(), generation, revision)?.pending(revision) == true
        }
    }

    internal fun claim(value: String, generation: Long, revision: Long, eligible: BooleanSupplier): Boolean {
        val address = address(value) ?: return false
        return try {
            persistence.access { dao ->
                val session = dao.currentSession(dao.profile(address)?.profile(), generation, revision) ?: return@access false
                if (!session.pending(revision) || !eligible.asBoolean) return@access false
                dao.put(session.handled(revision))
                // Roll back if runtime eligibility was revoked during the update.
                if (!eligible.asBoolean) throw CancellationException("Restore attempt expired")
                true
            }
        } catch (_: CancellationException) {
            false
        }
    }

    internal fun rememberQualityTag(address: String, actual: CodecState, eligible: BooleanSupplier) {
        if (actual.v5Tag == null) return
        persistence.access(changed = true) { dao ->
            if (!eligible.asBoolean) return@access
            val stored = dao.profile(address)
            val request = stored?.profile()?.request
            if (stored != null && request != null) stored.withObservedQuality(request, actual)?.let(dao::put)
            if (!eligible.asBoolean) throw CancellationException("Profile request expired")
        }
    }

    internal fun recordResult(
        value: String, generation: Long, revision: Long, message: String, actual: CodecState?,
        eligible: BooleanSupplier,
    ): Boolean {
        val address = address(value) ?: return false
        val observation = actual?.takeIf { it.v5Tag != null }
        return try {
            persistence.transact { dao, needsFacts ->
                dao.recordCurrentResult(address, generation, revision, message, observation, needsFacts, eligible)
            }
        } catch (_: CancellationException) {
            false
        }
    }

    fun describeSession(value: String?): String {
        val address = address(value) ?: return "stored=none"
        return try {
            persistence.access { dao ->
                val session = dao.session(address) ?: return@access "stored=none"
                "stored={connected=${session.connected} generation=${session.generation} attempted=${session.attempted}}"
            }
        } catch (_: RuntimeException) { "stored=unavailable" }
    }

    fun result(value: String?): String? {
        val address = address(value) ?: return null
        return persistence.access { it.result(address) }
    }

    fun backgroundError(): String = persistence.access { checkNotNull(it.state()).backgroundError }
    fun backgroundError(message: String?, eligible: BooleanSupplier = BooleanSupplier { true }) {
        persistence.execute {
            persistence.access { dao ->
                val updated = checkNotNull(dao.state()).copy(backgroundError = bounded(message))
                if (eligible.asBoolean) dao.put(updated)
            }
        }
    }

    companion object {
        private val addressPattern = Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")

        fun address(value: String?): String? =
            value?.takeIf(addressPattern::matches)?.uppercase(Locale.ROOT)
    }
}

private fun pendingSession(profile: StoredProfile, session: StoredSession?): Long {
    if (session == null || !session.pending(profile.revision) || !profile.enabled || profile.profile() == null) return 0
    return session.generation
}

private fun ProfileDao.currentSession(profile: DeviceProfile?, generation: Long, revision: Long): StoredSession? {
    if (profile == null || !profile.enabled || profile.revision != revision || checkNotNull(state()).paused) return null
    return session(profile.address)?.takeIf { it.connected && it.generation == generation }
}

private fun StoredProfile.withObservedQuality(request: CodecRequest, actual: CodecState): StoredProfile? {
    val updated = request.withLhdcTag(actual)
    if (updated == request) return null
    val bitrate = updated.lhdcQuality ?: return null
    val word = StoredProfile.storedBitrate(request.id, bitrate) ?: return null
    return copy(quality = word)
}

/** Runs inside ProfileStore's transaction so the result and observed quality commit together. */
internal fun ProfileDao.recordCurrentResult(
    address: String, generation: Long, revision: Long, message: String, observation: CodecState?,
    needsFacts: Boolean, eligible: BooleanSupplier,
): Pair<Boolean, ProfileFacts?> {
    fun declined() = false to if (needsFacts) readFacts() else null

    val stored = profile(address) ?: return declined()
    val profile = stored.profile() ?: return declined()
    if (currentSession(profile, generation, revision) == null) return declined()
    val timestamp = DateFormat.getDateTimeInstance().format(Date())
    if (!eligible.asBoolean) return declined()
    put(StoredResult(address, "$timestamp\n${bounded(message)}"))
    val qualityUpdate = observation?.let { stored.withObservedQuality(profile.request, it) }
    qualityUpdate?.let(::put)
    val facts = if (qualityUpdate != null || needsFacts) readFacts() else null
    // Check after snapshot SQL and decoding, before Room can commit the result or publish its facts.
    if (!eligible.asBoolean) throw CancellationException("Restore result expired")
    return true to facts
}

private fun bounded(value: String?) = value.orEmpty().take(2048)
