// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import com.myuverr.codecobo.core.v5Tag
import com.myuverr.codecobo.core.withLhdcTag
import java.util.concurrent.CancellationException
import java.util.function.BooleanSupplier

internal data class ProfileDiagnostics(
    val state: RestoreState,
    val rows: List<ProfileDiagnosticRow>,
)

internal enum class RestoreEligibility { PENDING, PAUSED, NO_PROFILE, DISCONNECTED, ALREADY_ATTEMPTED, DISABLED, INVALID_PROFILE, NO_PENDING_SESSION }
internal enum class RestoreAvailability { ACTIVE, PAUSED, NO_ENABLED_PROFILES }
internal enum class RestoreFinalization { NO_LONGER_CURRENT, ELIGIBLE, QUALITY_UPDATED }

internal data class RestoreCandidate(
    val eligibility: RestoreEligibility, val session: Long? = null, val revision: Long? = null,
) {
    fun pendingSession(expected: Long? = null): Long? =
        if (eligibility != RestoreEligibility.PENDING) null
        else requireNotNull(session).takeIf { it != 0L && (expected == null || it == expected) }
}

// The published snapshot and the live DAO each supply their own pause and profile facts.
internal inline fun deviceRestoreEnabled(paused: Boolean, profile: () -> DeviceProfile?): Boolean =
    !paused && profile()?.enabled == true

internal fun restoreProfileCurrent(paused: Boolean, profile: DeviceProfile?, revision: Long): Boolean =
    deviceRestoreEnabled(paused) { profile?.takeIf { it.revision == revision } }

/** Synchronous operations belong on workers; UI consumes facts() and never waits for database I/O. */
class ProfileStore(context: Context) {
    private val persistence = ProfilePersistence.get(context)
    internal val publishedFacts get() = persistence.publishedFacts
    internal fun facts() = persistence.facts()
    fun presenceFacts(): ProfileFacts? = facts().value.facts
    fun execute(action: Runnable): Boolean = persistence.execute { action.run() }

    fun get(value: String?): DeviceProfile? {
        val address = normalizeBluetoothAddress(value) ?: return null
        return persistence.access { it.profile(address)?.profile() }
    }

    internal fun restoreAvailability(): RestoreAvailability = persistence.access { dao ->
        when {
            checkNotNull(dao.state()).paused -> RestoreAvailability.PAUSED
            dao.enabledProfiles().any { it.profile() != null } -> RestoreAvailability.ACTIVE
            else -> RestoreAvailability.NO_ENABLED_PROFILES
        }
    }

    internal fun activeFor(value: String?): Boolean {
        val address = normalizeBluetoothAddress(value) ?: return false
        return persistence.access { dao ->
            deviceRestoreEnabled(checkNotNull(dao.state()).paused) { dao.profile(address)?.profile() }
        }
    }

    internal fun commitVerified(
        value: String,
        name: String,
        codecName: String,
        target: CodecRequest,
        eligible: BooleanSupplier,
    ): Long? {
        val address = normalizeBluetoothAddress(value) ?: return null
        return mutateManually(eligible) { dao ->
            val stored = dao.profile(address)
            val previous = stored?.profile()
            val next = StoredProfile.from(address, name, codecName, target, enabled = true, revision = 0)
                ?: return@mutateManually null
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
            revision
        }
    }

    internal fun setEnabled(value: String, enabled: Boolean, eligible: BooleanSupplier): Boolean {
        val address = normalizeBluetoothAddress(value) ?: return false
        return mutateManually(eligible) { dao ->
            val previous = dao.profile(address) ?: return@mutateManually null
            if (previous.profile() == null) return@mutateManually null
            if (previous.enabled != enabled) {
                val state = checkNotNull(dao.state())
                val revision = Math.addExact(state.revision, 1)
                dao.put(previous.copy(enabled = enabled, revision = revision))
                if (enabled) dao.markConnectionHandled(address, revision)
                dao.put(state.copy(revision = revision))
            }
            true
        } ?: false
    }

    private fun <T : Any> mutateManually(eligible: BooleanSupplier, action: (ProfileDao) -> T?): T? =
        persistence.transact { dao, _ -> dao.manualMutation(eligible, action) }

    // Saving or enabling a profile is not a new connection. It settles that revision on this connection.
    private fun ProfileDao.markConnectionHandled(address: String, revision: Long) {
        session(address)?.takeIf { it.pending(revision) }?.let { put(it.handled(revision)) }
    }

    fun remove(value: String?, revision: Long): Boolean {
        val address = normalizeBluetoothAddress(value) ?: return false
        return persistence.access(changed = true) { dao ->
            if (dao.deleteProfile(address, revision) == 0) return@access false
            dao.deleteSession(address)
            true
        }
    }

    internal fun setPaused(value: Boolean, diagnostic: DiagnosticOperation) {
        val changed = try {
            persistence.access(changed = true) { dao ->
                val state = checkNotNull(dao.state())
                val different = state.paused != value
                if (different) dao.put(state.copy(paused = value))
                different
            }
        } catch (failure: RuntimeException) {
            diagnostic.failure("restore.pause_commit_unconfirmed", failure) { flag("paused", value) }
            throw failure
        }
        diagnostic.event("restore.pause_committed") {
            flag("paused", value); flag("changed", changed)
        }
    }

    internal fun connectedSession(address: String): StoredSession? = persistence.access { dao ->
        dao.session(address)?.takeIf(StoredSession::connected)
    }

    internal fun recordInferredDisconnect(observed: StoredSession, eligible: BooleanSupplier) {
        persistence.access { dao -> dao.recordInferredDisconnect(observed, eligible) }
    }

    internal data class ConnectionRecord(val session: Long, val changed: Boolean)

    internal fun recordConnection(value: String?, connected: Boolean, eligible: BooleanSupplier): ConnectionRecord {
        val address = normalizeBluetoothAddress(value) ?: return ConnectionRecord(0, false)
        return persistence.access { dao -> dao.recordConnection(address, connected, eligible) }
    }

    internal fun restoreCandidate(value: String?): RestoreCandidate {
        val address = normalizeBluetoothAddress(value) ?: return RestoreCandidate(RestoreEligibility.NO_PROFILE)
        return persistence.access { dao ->
            if (checkNotNull(dao.state()).paused) return@access RestoreCandidate(RestoreEligibility.PAUSED)
            val profile = dao.profile(address) ?: return@access RestoreCandidate(RestoreEligibility.NO_PROFILE)
            restoreCandidate(profile, dao.session(address))
        }
    }

    internal fun anyPendingRestore(): RestoreEligibility = persistence.access { dao ->
        if (checkNotNull(dao.state()).paused) return@access RestoreEligibility.PAUSED
        val sessions = dao.connectedSessions().associateBy(StoredSession::address)
        if (sessions.isNotEmpty() && dao.enabledProfiles().any {
            restoreCandidate(it, sessions[it.address]).pendingSession() != null
        }) RestoreEligibility.PENDING else RestoreEligibility.NO_PENDING_SESSION
    }

    fun resetConnections() { persistence.access { it.deleteSessions() } }

    fun current(value: String?, generation: Long, revision: Long): Boolean {
        val address = normalizeBluetoothAddress(value) ?: return false
        return persistence.access { dao ->
            dao.currentSession(dao.profile(address)?.profile(), generation, revision) != null
        }
    }

    /** Fast final dispatch guard. Room remains authoritative before admission and at finalization. */
    internal fun publishedRestoreCurrent(address: String, revision: Long): Boolean =
        persistence.publishedFacts?.restoreCurrent(address, revision) == true

    internal fun pendingRestore(value: String, generation: Long, revision: Long): Boolean {
        val address = normalizeBluetoothAddress(value) ?: return false
        return persistence.access { dao ->
            dao.currentSession(dao.profile(address)?.profile(), generation, revision)?.pending(revision) == true
        }
    }

    internal fun claim(value: String, generation: Long, revision: Long, eligible: BooleanSupplier): Boolean {
        val address = normalizeBluetoothAddress(value) ?: return false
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
        mutateManually(eligible) { dao ->
            val stored = dao.profile(address)
            val request = stored?.profile()?.request
            if (stored != null && request != null) stored.withObservedQuality(request, actual)?.let(dao::put)
            Unit
        }
    }

    internal fun finishRestore(
        value: String, generation: Long, revision: Long, actual: CodecState?, eligible: BooleanSupplier,
    ): RestoreFinalization {
        val address = normalizeBluetoothAddress(value) ?: return RestoreFinalization.NO_LONGER_CURRENT
        val observation = actual?.takeIf { it.v5Tag != null }
        return try {
            persistence.transact { dao, needsFacts ->
                dao.completeCurrentRestore(address, generation, revision, observation, needsFacts, eligible)
            }
        } catch (_: CancellationException) {
            RestoreFinalization.NO_LONGER_CURRENT
        }
    }

    internal fun diagnosticSnapshot(): ProfileDiagnostics = persistence.transact { dao, _ ->
        val state = checkNotNull(dao.state())
        ProfileDiagnostics(state, dao.diagnosticRows()) to null
    }
}

internal fun ProfileDao.recordConnection(
    address: String, connected: Boolean, eligible: BooleanSupplier,
): ProfileStore.ConnectionRecord {
    val previous = session(address)
    if (previous?.connected == connected && previous.generation > 0)
        return ProfileStore.ConnectionRecord(previous.generation, false)
    return replaceConnection(address, connected, eligible)
}

internal fun ProfileDao.recordInferredDisconnect(
    observed: StoredSession, eligible: BooleanSupplier,
) {
    val current = session(observed.address) ?: return
    if (!current.connectedIn(observed.generation)) return
    replaceConnection(observed.address, false, eligible)
}

private fun ProfileDao.replaceConnection(
    address: String, connected: Boolean, eligible: BooleanSupplier,
): ProfileStore.ConnectionRecord {
    val state = checkNotNull(state())
    val generation = Math.addExact(state.generation, 1)
    if (!eligible.asBoolean) return ProfileStore.ConnectionRecord(0, false)
    put(StoredSession(address, connected, generation))
    put(state.copy(generation = generation))
    return ProfileStore.ConnectionRecord(generation, true)
}

internal fun <T : Any> ProfileDao.manualMutation(
    eligible: BooleanSupplier, action: (ProfileDao) -> T?,
): Pair<T?, ProfileFacts?> {
    val result = if (eligible.asBoolean) action(this) else null
    return result to factsBeforeCommit(readSnapshot = true, eligible.takeIf { result != null },
        "Profile request expired")
}

private fun ProfileDao.factsBeforeCommit(
    readSnapshot: Boolean, eligible: BooleanSupplier?, expired: String,
): ProfileFacts? {
    val facts = if (readSnapshot) readFacts() else null
    // Snapshot SQL and decoding may outlive eligibility. Abort before Room commits or publishes facts.
    if (eligible?.asBoolean == false) throw CancellationException(expired)
    return facts
}

private fun restoreCandidate(profile: StoredProfile, session: StoredSession?): RestoreCandidate {
    val eligibility = when {
        session == null || !session.connected -> RestoreEligibility.DISCONNECTED
        !session.pending(profile.revision) -> RestoreEligibility.ALREADY_ATTEMPTED
        !profile.enabled -> RestoreEligibility.DISABLED
        profile.profile() == null -> RestoreEligibility.INVALID_PROFILE
        else -> RestoreEligibility.PENDING
    }
    return RestoreCandidate(eligibility, session?.generation, profile.revision)
}

private fun ProfileDao.currentSession(profile: DeviceProfile?, generation: Long, revision: Long): StoredSession? {
    if (profile == null || !restoreProfileCurrent(checkNotNull(state()).paused, profile, revision)) return null
    return session(profile.address)?.takeIf { it.connectedIn(generation) }
}

private fun StoredProfile.withObservedQuality(request: CodecRequest, actual: CodecState): StoredProfile? {
    val updated = request.withLhdcTag(actual)
    if (updated == request) return null
    val bitrate = updated.lhdcQuality ?: return null
    val word = StoredProfile.storedBitrate(request.id, bitrate) ?: return null
    return copy(quality = word)
}

/** The caller may refresh only if this exact connection and revision are still current. */
internal fun ProfileDao.completeCurrentRestore(
    address: String, generation: Long, revision: Long, observation: CodecState?,
    needsFacts: Boolean, eligible: BooleanSupplier,
): Pair<RestoreFinalization, ProfileFacts?> {
    fun declined() = RestoreFinalization.NO_LONGER_CURRENT to if (needsFacts) readFacts() else null

    val stored = profile(address) ?: return declined()
    val profile = stored.profile() ?: return declined()
    if (currentSession(profile, generation, revision) == null) return declined()
    if (!eligible.asBoolean) return declined()
    val qualityUpdate = observation?.let { stored.withObservedQuality(profile.request, it) }
    qualityUpdate?.let(::put)
    val facts = factsBeforeCommit(qualityUpdate != null || needsFacts, eligible, "Restore finalization expired")
    return (if (qualityUpdate == null) RestoreFinalization.ELIGIBLE else RestoreFinalization.QUALITY_UPDATED) to facts
}
