// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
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

    fun hasModes(address: String?): Boolean = modes(address).isNotEmpty()

    /** A synchronous read for background callers; the UI consumes facts() instead. */
    fun modes(address: String?): Map<VendorMode, Boolean> {
        val address = ProfileStore.address(address) ?: return emptyMap()
        return read().modes[address].orEmpty()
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
        val io = ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(64),
            { task -> Thread(task, "vendor-modes-io").apply { isDaemon = true } },
        )
    }
}
