// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AbsoluteVolumePreferencesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `legacy addresses survive saving and removing a named preference`() = runBlocking {
        val legacy = "AA:BB:CC:DD:EE:01"
        val named = "AA:BB:CC:DD:EE:02"
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val store = PreferenceDataStoreFactory.create(scope = scope) {
            folder.root.resolve("absolute_volume.preferences_pb")
        }
        try {
            store.edit { it[stringSetPreferencesKey("disabled_devices")] = setOf(legacy.lowercase()) }
            val preferences = AbsoluteVolumePreferences(store)
            assertEquals(mapOf(legacy to null), preferences.read())

            assertEquals(mapOf(legacy to null, named to "Headphones"), preferences.set(named, true, "Headphones"))
            assertEquals(mapOf(legacy to null), preferences.set(named, false, null))
            assertEquals(mapOf(legacy to null, named to null), preferences.set(named, true, null))
            assertEquals(mapOf(legacy to null, named to null), preferences.read())
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
