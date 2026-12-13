// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import android.bluetooth.BluetoothCodecConfig
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.v5Tag
import com.myuverr.codecobo.core.withLhdcTag
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.function.BooleanSupplier
import java.util.concurrent.CancellationException

/** Synchronous operations belong on workers; UI consumes facts() and never waits for database I/O. */
class ProfileStore(private val context: Context) {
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
        !checkNotNull(dao.state()).paused && dao.profiles().any { it.enabled && it.profile() != null }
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
            val next = StoredProfile.from(address, name, codecName, savedTarget(address, target), enabled = true, revision = 0)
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

    /**
     * A low-latency write makes the output look like 48 kHz, 16 bit at 0x8000. That overlay is what
     * the switch replaces and restores around, so it must never become the saved target itself.
     */
    private fun savedTarget(address: String, target: CodecRequest): CodecRequest {
        val word = target.lhdcQuality?.encodedWord() ?: return target
        if (target.sampleRate != BluetoothCodecConfig.SAMPLE_RATE_48000 ||
            target.bitsPerSample != BluetoothCodecConfig.BITS_PER_SAMPLE_16 || word != LOW_LATENCY_WORD
        ) return target
        val restore = VendorModeStore(context).latencyRestore(address) ?: return target
        return target.copy(
            sampleRate = restore.sampleRate,
            bitsPerSample = restore.bitsPerSample,
            channelMode = restore.channelMode,
            lhdcQuality = restore.specific.one.takeIf { it != 0L }?.let(LhdcCodec.V5::decode) ?: target.lhdcQuality,
        )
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

    private fun ProfileDao.pendingSession(profile: StoredProfile): Long {
        if (!profile.enabled || profile.profile() == null) return 0
        return session(profile.address)?.takeIf { it.pending(profile.revision) }?.generation ?: 0
    }

    fun pendingRestoreSession(value: String?): Long {
        val address = address(value) ?: return 0
        return persistence.access { dao ->
            if (checkNotNull(dao.state()).paused) return@access 0
            dao.profile(address)?.let { dao.pendingSession(it) } ?: 0
        }
    }

    fun hasPendingRestore(): Boolean = persistence.access { dao ->
        !checkNotNull(dao.state()).paused && dao.profiles().any { dao.pendingSession(it) != 0L }
    }

    fun resetConnections() { persistence.access { it.deleteSessions() } }

    private fun ProfileDao.currentSession(address: String, generation: Long, revision: Long): StoredSession? {
        val profile = profile(address) ?: return null
        val session = session(address) ?: return null
        return session.takeIf {
            profile.profile() != null && profile.enabled && profile.revision == revision &&
                !checkNotNull(state()).paused && it.connected && it.generation == generation
        }
    }

    fun current(value: String?, generation: Long, revision: Long): Boolean {
        val address = address(value) ?: return false
        return persistence.access { it.currentSession(address, generation, revision) != null }
    }

    internal fun claim(value: String?, generation: Long, revision: Long, eligible: BooleanSupplier): Boolean {
        val address = address(value) ?: return false
        return persistence.access { dao ->
            val session = dao.currentSession(address, generation, revision) ?: return@access false
            // The receipt can be revoked while this transaction is waiting for the I/O slot.
            if (!session.pending(revision) || !eligible.asBoolean) return@access false
            dao.put(session.handled(revision))
            true
        }
    }

    internal fun rememberQualityTag(address: String, actual: CodecState, eligible: BooleanSupplier) {
        if (actual.v5Tag == null) return
        persistence.access(changed = true) { dao ->
            if (!eligible.asBoolean) return@access
            dao.rememberQualityTag(address, actual)
            if (!eligible.asBoolean) throw CancellationException("Profile request expired")
        }
    }

    private fun ProfileDao.rememberQualityTag(address: String, actual: CodecState) {
        val stored = profile(address) ?: return
        val request = stored.profile()?.request ?: return
        val updated = request.withLhdcTag(actual)
        if (updated == request) return
        val bitrate = updated.lhdcQuality ?: return
        val word = StoredProfile.storedBitrate(request.id, bitrate) ?: return
        put(stored.copy(quality = word))
    }

    @JvmOverloads
    fun recordResult(
        value: String?, generation: Long, revision: Long, message: String?, actual: CodecState? = null,
        eligible: BooleanSupplier = BooleanSupplier { true },
    ): Boolean {
        val address = address(value) ?: return false
        val observation = actual?.takeIf { it.v5Tag != null }
        return persistence.access(changed = observation != null) { dao ->
            if (dao.currentSession(address, generation, revision) == null) return@access false
            val result = StoredResult(address, DateFormat.getDateTimeInstance().format(Date()) + "\n" + bounded(message))
            if (!eligible.asBoolean) return@access false
            dao.put(result)
            observation?.let { dao.rememberQualityTag(address, it) }
            true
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
    @JvmOverloads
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

        @JvmStatic
        fun address(value: String?): String? =
            value?.takeIf(addressPattern::matches)?.uppercase(Locale.ROOT)

        private fun bounded(value: String?) = value.orEmpty().take(2048)
    }
}

/** The codecSpecific1 word the low-latency overlay writes: tag 0x8000 at level 0. */
private const val LOW_LATENCY_WORD = 0x8000L
