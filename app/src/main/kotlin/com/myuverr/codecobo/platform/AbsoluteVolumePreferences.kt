// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import kotlinx.coroutines.flow.first

private val Context.volumePreferences by preferencesDataStore(name = "absolute_volume")

internal class AbsoluteVolumePreferences(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.volumePreferences)

    suspend fun read(): Map<String, String?> = store.data.first().records()

    // The caller normalizes the address before using it for edit identity and storage.
    suspend fun set(address: String, enabled: Boolean, name: String?): Map<String, String?> =
        store.edit { preferences ->
            val addresses = preferences.disabledAddresses()
            if (enabled) addresses.add(address) else addresses.remove(address)
            if (addresses.isEmpty()) preferences.remove(disabled) else preferences[disabled] = addresses
            if (!enabled) preferences.remove(nameKey(address))
            else if (!name.isNullOrBlank() && !name.equals(address, ignoreCase = true)) {
                preferences[nameKey(address)] = name
            }
        }.records()

    private fun Preferences.disabledAddresses(): MutableSet<String> =
        this[disabled].orEmpty().mapNotNullTo(linkedSetOf(), ::normalizeBluetoothAddress)

    private fun Preferences.records() = disabledAddresses().associateWith { this[nameKey(it)] }

    private companion object {
        // Membership remains in the legacy key. Names are optional metadata, never membership.
        val disabled = stringSetPreferencesKey("disabled_devices")
        fun nameKey(address: String) = stringPreferencesKey("name_$address")
    }
}
