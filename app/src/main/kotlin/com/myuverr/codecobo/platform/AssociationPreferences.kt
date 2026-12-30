// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.associationPreferences by preferencesDataStore(name = "association")

/** Process-owned so a consent decision can finish writing after the Activity closes. Called on main. */
internal class AssociationPreferences(private val store: DataStore<Preferences>, private val scope: CoroutineScope) {
    private class Intent(var pending: Boolean?) {
        val revision = UUID.randomUUID().toString()
    }

    private val latest = mutableMapOf<String, Intent>()
    private val writes = Mutex()

    fun pauseRevision(address: String): String? = latest[requireNotNull(normalizeBluetoothAddress(address))]?.revision

    fun pauseAfterConsent(address: String, atLaunch: String?): Boolean {
        // A restored prompt can predate this process, but must not undo a newer decision here.
        val current = pauseRevision(address)
        if (current != null && current != atLaunch) return false
        setPaused(address, true)
        return true
    }

    suspend fun paused(address: String): Boolean {
        val key = requireNotNull(normalizeBluetoothAddress(address))
        latest[key]?.pending?.let { return it }
        return writes.withLock {
            latest[key]?.pending?.let { return@withLock it }
            val stored = key in store.data.first()[pausedDevices].orEmpty()
            // A decision can arrive during the read but cannot commit until this lock is released.
            latest[key]?.pending ?: stored
        }
    }

    fun setPaused(address: String, paused: Boolean) {
        val key = requireNotNull(normalizeBluetoothAddress(address))
        val intent = Intent(paused)
        latest[key] = intent
        scope.launch {
            writes.withLock {
                if (latest[key] !== intent) return@withLock
                try {
                    store.edit { preferences ->
                        val addresses = preferences[pausedDevices].orEmpty()
                        val updated = if (paused) addresses + key else addresses - key
                        if (updated.isEmpty()) preferences.remove(pausedDevices)
                        else preferences[pausedDevices] = updated
                    }
                    // Keep the revision after persisting so an older system prompt still cannot overwrite it.
                    intent.pending = null
                } catch (error: IOException) {
                    // Honor the newest choice in this process even when it cannot be written.
                    Log.w("AssociationPreferences", "Could not persist automatic association preference", error)
                }
            }
        }
    }

    companion object {
        private val pausedDevices = stringSetPreferencesKey("paused_devices")
        private var instance: AssociationPreferences? = null

        fun get(context: Context): AssociationPreferences = instance ?: AssociationPreferences(
            context.applicationContext.associationPreferences,
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        ).also { instance = it }
    }
}
