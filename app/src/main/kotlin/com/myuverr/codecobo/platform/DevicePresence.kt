// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import java.util.IdentityHashMap
import java.util.concurrent.Executors

/** Observes this app's existing device associations. */
internal object DevicePresence {
    private val lock = Any()
    private val worker = Executors.newSingleThreadExecutor()
    private val syncing = IdentityHashMap<Context, Sync>()

    private class Sync(var force: Boolean, var dirty: Boolean = false)

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences("device_presence", Context.MODE_PRIVATE)

    fun sync(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        synchronized(lock) {
            val pending = syncing[app]
            if (pending != null) {
                pending.dirty = true
                pending.force = pending.force || force
                return
            }
            val state = Sync(force)
            syncing[app] = state
            worker.execute {
                while (true) {
                    val refresh = synchronized(lock) {
                        val requested = state.force
                        state.force = false
                        state.dirty = false
                        requested
                    }
                    reconcile(app, refresh)
                    synchronized(lock) {
                        if (!state.dirty) {
                            syncing.remove(app)
                            return@execute
                        }
                    }
                }
            }
        }
    }

    data class Demand(val codec: Boolean?, val volume: Boolean?) {
        fun observes(): Boolean = codec == true || volume == true
        fun unknown(): Boolean = codec == null || volume == null
    }

    fun demand(status: Boolean, facts: ProfileFacts?, address: String, volume: Boolean?): Demand =
        Demand(publishedCodecDemand(status, facts, address), volume)

    fun publishedCodecDemand(status: Boolean, facts: ProfileFacts?, address: String?): Boolean? {
        if (status) return true
        if (facts == null) return null
        return deviceRestoreEnabled(facts.paused) { facts.profile(address) }
    }

    fun codecWanted(context: Context, address: String?): Boolean =
        StatusNotifications.enabled(context) || ProfileStore(context).activeFor(address)

    private data class Association(val id: Int, val address: String)

    private fun manager(context: Context): CompanionDeviceManager =
        checkNotNull(context.getSystemService(CompanionDeviceManager::class.java)) {
            "Companion device service unavailable"
        }

    private fun records(manager: CompanionDeviceManager): Map<String, Association> = buildMap {
        for (info in manager.myAssociations) {
            if (!CompanionAssociations.normalAssociation(info)) continue
            val mac = info.deviceMacAddress ?: continue
            val address = normalizeBluetoothAddress(mac.toString()) ?: continue
            put("${info.id}|$address", Association(info.id, address))
        }
    }

    fun resolve(context: Context, id: Int): Result<String?> = try {
        Result.success(records(manager(context)).values.firstOrNull { it.id == id }?.address)
    } catch (error: RuntimeException) {
        note(context, "Association check failed: ${error.javaClass.simpleName}")
        Result.failure(error)
    } catch (error: LinkageError) {
        note(context, "Association check failed: ${error.javaClass.simpleName}")
        Result.failure(error)
    }

    private fun reconcile(context: Context, force: Boolean) {
        val saved = prefs(context)
        val registered = HashSet(saved.getStringSet("registered", emptySet())!!)
        var error = ""
        try {
            val manager = manager(context)
            val records = records(manager)
            registered.retainAll(records.keys)
            val volume = AbsoluteVolumeControl.presencePreferences(context)
            val nearby = StatusNotifications.nearby(context)
            val status = StatusNotifications.enabled(context)
            val facts = if (records.isNotEmpty() && nearby && !status) ProfileStore(context).presenceFacts() else null
            for ((key, association) in records) {
                val address = association.address
                val demand = demand(status, facts, address, volume?.contains(address))
                try {
                    if (nearby && demand.observes()) {
                        if (force || key !in registered) {
                            observe(manager, association, start = true)
                            registered.add(key)
                            RestoreTrace.event(context, "", "companion_observer",
                                "connection.observation_registered", address) { number("association", association.id) }
                        }
                    } else if (!nearby || !demand.unknown()) {
                        observe(manager, association, start = false)
                        registered.remove(key)
                    }
                } catch (failure: Exception) {
                    error = observationFailure(context, failure)
                } catch (failure: LinkageError) {
                    error = observationFailure(context, failure)
                }
            }
            val committed = saved.edit().putStringSet("registered", registered).putString("error", error).commit()
            if (!committed) note(context, "Cannot save device presence state")
        } catch (failure: RuntimeException) {
            note(context, "Device presence observation failed: ${failure.javaClass.simpleName}")
        } catch (failure: LinkageError) {
            note(context, "Device presence observation failed: ${failure.javaClass.simpleName}")
        }
    }

    private fun observationFailure(context: Context, failure: Throwable): String {
        val message = "Device presence observation failed: ${failure.javaClass.simpleName}: ${failure.message}"
        RestoreTrace.failure(context, "", "companion_observer", "connection.observation_failed", failure)
        return message
    }

    private fun observe(manager: CompanionDeviceManager, association: Association, start: Boolean) {
        if (Build.VERSION.SDK_INT >= 36) {
            Api36.observe(manager, association.id, start)
        } else {
            // On API 33–35, only the address overloads are available.
            @Suppress("DEPRECATION")
            if (start) manager.startObservingDevicePresence(association.address)
            else manager.stopObservingDevicePresence(association.address)
        }
    }

    @RequiresApi(36)
    private object Api36 {
        fun observe(manager: CompanionDeviceManager, id: Int, start: Boolean) {
            val request = ObservingDevicePresenceRequest.Builder().setAssociationId(id).build()
            if (start) manager.startObservingDevicePresence(request)
            else manager.stopObservingDevicePresence(request)
        }
    }

    private fun note(context: Context, error: String) {
        prefs(context).edit { putString("error", error) }
    }

    fun describe(context: Context): String {
        val saved = prefs(context)
        val error = saved.getString("error", "")!!
        val count = saved.getStringSet("registered", emptySet())!!.size
        return "presence_registered_count=$count presence_error_text=" +
            if (error.isEmpty()) "none" else "retained_not_exported"
    }
}
