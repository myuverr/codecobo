// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.myuverr.codecobo.controller.HomeAssociationChecks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssociationPreferencesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `explicit Home retry clears the pause while inspection is pending and wins over an older rejection`() = runBlocking {
        val first = "AA:BB:CC:DD:EE:01"
        val second = "AA:BB:CC:DD:EE:02"
        val disk = Job()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + disk)) {
            folder.root.resolve("association.preferences_pb")
        }
        try {
            val (preferences, older) = coroutineScope {
                val preferences = AssociationPreferences(store, this)
                val revisionAtLaunch = preferences.pauseRevision(first)
                assertTrue(preferences.pauseAfterConsent(first, revisionAtLaunch))
                assertTrue(preferences.paused(first))
                assertFalse(preferences.paused(second))

                val older = preferences.pauseRevision(first)
                val checks = HomeAssociationChecks()
                val unavailable = HomeAssociationChecks.Target(first, shizuku = true, shizukuReady = false)
                fun retry() = checks.requestRetry(first) { preferences.setPaused(it, false) }

                checks.updateTarget(unavailable)
                retry()
                assertTrue(preferences.paused(first))

                checks.updateTarget(unavailable.copy(shizukuReady = true))
                val inspection = checkNotNull(checks.start())
                // Returning from access settings starts only an automatic check.
                assertTrue(preferences.paused(first))
                retry()
                assertTrue(checks.current(inspection))
                assertFalse(preferences.paused(first))

                // Finishing a check or leaving Home does not own the user's pause choice.
                checks.navigationHidden()
                checks.finish(inspection)
                assertFalse(preferences.paused(first))
                preferences to older
            }
            // The later retry still wins after its pending write has been removed.
            assertFalse(preferences.pauseAfterConsent(first, older))
            assertFalse(preferences.paused(first))
        } finally {
            disk.cancelAndJoin()
        }
    }

    @Test fun `latest retry wins over a slow cancellation write and preserves another device's pause`() = runBlocking {
        val first = "AA:BB:CC:DD:EE:01"
        val second = "AA:BB:CC:DD:EE:02"
        val file = folder.root.resolve("association.preferences_pb")
        val disk = Job()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + disk)) { file }
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val slow = object : DataStore<Preferences> by store {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                store.updateData { data ->
                    writeStarted.complete(Unit)
                    releaseWrite.await()
                    transform(data)
                }
        }
        try {
            coroutineScope {
                val preferences = AssociationPreferences(slow, this)
                assertFalse(preferences.paused(first))
                preferences.setPaused(first.lowercase(), true)
                writeStarted.await()
                try {
                    assertTrue(preferences.paused(first))
                    preferences.setPaused(first, false)
                    preferences.setPaused(second, true)
                    assertFalse(preferences.paused(first))
                    assertTrue(preferences.paused(second))
                } finally {
                    releaseWrite.complete(Unit)
                }
            }
        } finally {
            disk.cancelAndJoin()
        }

        val reopened = Job()
        try {
            val persisted = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + reopened)) { file }
            val preferences = AssociationPreferences(persisted, this)
            assertFalse(preferences.paused(first))
            assertTrue(preferences.paused(second.lowercase()))
        } finally {
            reopened.cancelAndJoin()
        }
    }
}
