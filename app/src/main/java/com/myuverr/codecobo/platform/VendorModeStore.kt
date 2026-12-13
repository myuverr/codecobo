// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Device-side switches that are not part of a saved codec configuration. */
enum class VendorMode { HI_RES, LOW_LATENCY }

/**
 * Per-device vendor switch states.
 *
 * These states outlive a connection, so a reconnect can put the earbuds back into the mode the user
 * chose. They are kept apart from saved codec configurations because neither switch is an A2DP
 * parameter, and a device may have a mode without any saved codec configuration.
 */
class VendorModeStore(context: Context) {
    private val app = context.applicationContext
    private val committed = MutableLiveData(Facts(emptyMap()))

    /** Immutable committed facts; a read is published after the first load. */
    data class Facts(val modes: Map<String, Map<VendorMode, Boolean>>) {
        fun known(address: String?, mode: VendorMode): Boolean =
            modes[ProfileStore.address(address)]?.containsKey(mode) == true
        fun enabled(address: String?, mode: VendorMode): Boolean =
            modes[ProfileStore.address(address)]?.get(mode) == true
        fun addresses(): Set<String> = modes.keys
    }

    fun facts(): LiveData<Facts> {
        execute { committed.postValue(read()) }
        return committed
    }

    /** A synchronous read for background callers such as the metadata reader. */
    fun snapshot(): Facts = read()

    /**
     * Whether the app does its own work after a boot: listening for the Bluetooth connection and
     * applying the saved preset the moment a known earbud connects. One switch for the whole app.
     */
    fun bootAutoStart(): Boolean = preferences().getBoolean(BOOT_KEY, true)

    fun setBootAutoStart(enabled: Boolean) {
        execute { preferences().edit { putBoolean(BOOT_KEY, enabled) } }
    }

    fun hasModes(address: String?): Boolean = modes(address).isNotEmpty()

    /** A synchronous read for background callers; the UI consumes facts() instead. */
    fun modes(address: String?): Map<VendorMode, Boolean> {
        val address = ProfileStore.address(address) ?: return emptyMap()
        return read().modes[address].orEmpty()
    }

    /**
     * Keeps the last two state snapshots so a system switch can be compared without ADB: capture
     * once with it off, capture again with it on, and read the difference.
     */
    fun recordSnapshot(address: String?, lines: List<String>) {
        val address = ProfileStore.address(address) ?: return
        val text = lines.joinToString("\n").take(MAX_SNAPSHOT)
        execute {
            val preferences = preferences()
            val current = preferences.getString(currentKey(address), null)
            preferences.edit {
                if (current != null) putString(previousKey(address), current)
                putString(currentKey(address), text)
            }
        }
    }

    fun diff(address: String?): List<String> {
        val address = ProfileStore.address(address) ?: return listOf("diff=unavailable")
        val preferences = preferences()
        val previous = preferences.getString(previousKey(address), null)?.split('\n')
        val current = preferences.getString(currentKey(address), null)?.split('\n')
        if (previous == null || current == null) return listOf("diff=need_two_snapshots")
        val before = previous.toSet()
        val after = current.toSet()
        return buildList {
            add("diff previous_lines=${previous.size} current_lines=${current.size}")
            for (line in previous) if (line !in after) add("- $line")
            for (line in current) if (line !in before) add("+ $line")
            if (size == 1) add("diff identical")
        }
    }

    /** The configurations of the two switches that have been probed on this device, as combinations. */
    fun coveredModes(address: String?): Set<Int> {
        val address = ProfileStore.address(address) ?: return emptySet()
        return preferences().getString(coveredKey(address), null)?.split(',')
            ?.mapNotNull { it.toIntOrNull() }?.toSet() ?: emptySet()
    }

    /** Records a probed combination and returns how many of the four are now covered. */
    fun markCovered(address: String?, combination: Int): Int {
        val address = ProfileStore.address(address) ?: return 0
        val next = coveredModes(address) + combination
        execute { preferences().edit { putString(coveredKey(address), next.sorted().joinToString(",")) } }
        return next.size
    }

    /** The configuration a low-latency write replaced, so the switch can put it back. */
    fun latencyRestore(address: String?): CodecState? {
        val address = ProfileStore.address(address) ?: return null
        return preferences().getString(restoreKey(address), null)?.let { stateOf(it) }
    }

    fun setLatencyRestore(address: String?, state: CodecState?) {
        val address = ProfileStore.address(address) ?: return
        val text = state?.let { valueOf(it) } ?: return
        execute { preferences().edit { putString(restoreKey(address), text) } }
    }

    private fun valueOf(state: CodecState): String = listOf(
        state.sampleRate.toLong(), state.bitsPerSample.toLong(), state.channelMode.toLong(),
        state.specific.one, state.specific.two, state.specific.three, state.specific.four,
    ).joinToString(",")

    private fun stateOf(text: String): CodecState? {
        val parts = text.split(',').mapNotNull { it.toLongOrNull() }
        if (parts.size != 7) return null
        // The codec identity is rebuilt from the capability when the configuration is written back.
        return CodecState(CodecId.Legacy(0), parts[0].toInt(), parts[1].toInt(), parts[2].toInt(),
            CodecSpecific(parts[3], parts[4], parts[5], parts[6]))
    }

    fun set(address: String?, mode: VendorMode, enabled: Boolean) {
        val address = ProfileStore.address(address) ?: return
        execute {
            preferences().edit { putBoolean(key(address, mode), enabled) }
            committed.postValue(read())
        }
    }

    private fun read(): Facts {
        val preferences = preferences()
        val modes = mutableMapOf<String, MutableMap<VendorMode, Boolean>>()
        for ((name, value) in preferences.all) {
            val address = ProfileStore.address(name.substringBefore('|')) ?: continue
            val mode = VendorMode.entries.firstOrNull { it.name == name.substringAfter('|') } ?: continue
            if (value !is Boolean) continue
            modes.getOrPut(address) { mutableMapOf() }[mode] = value
        }
        return Facts(modes)
    }

    private fun preferences() = app.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private fun key(address: String, mode: VendorMode) = "$address|${mode.name}"
    private fun currentKey(address: String) = "snapshot.current|$address"
    private fun previousKey(address: String) = "snapshot.previous|$address"
    private fun restoreKey(address: String) = "snapshot.restore|$address"
    private fun coveredKey(address: String) = "snapshot.covered|$address"

    private fun execute(action: () -> Unit): Boolean = try {
        io.execute {
            try {
                action()
            } catch (error: RuntimeException) {
                RestoreTrace.failure(app, "", "vendor_mode_storage", "storage.operation_failed", error)
            }
        }
        true
    } catch (_: RejectedExecutionException) {
        RestoreTrace.event(app, "", "vendor_mode_storage", "storage.queue_full", "")
        false
    }

    private companion object {
        const val NAME = "vendor_modes"
        const val BOOT_KEY = "boot.autostart"
        const val MAX_SNAPSHOT = 32_768
        val io = ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(64),
            { task -> Thread(task, "vendor-modes-io").apply { isDaemon = true } },
        )
    }
}
