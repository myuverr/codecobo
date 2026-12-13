// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.library

import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.AbsoluteVolumeWork
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.platform.BluetoothRepository
import com.myuverr.codecobo.platform.ProfileFacts
import com.myuverr.codecobo.platform.ProfileObservation
import com.myuverr.codecobo.ui.management.ManagementData
import com.myuverr.codecobo.ui.management.OwnAssociation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryStateTest {
    private val first = "AA:BB:CC:DD:EE:01"
    private val second = "AA:BB:CC:DD:EE:02"
    private val third = "AA:BB:CC:DD:EE:03"
    private val emptyProfiles = committed()
    private val emptyVolume = AbsoluteVolumeWork.Preferences(records = emptyMap())

    private fun profile(address: String) =
        DeviceProfile(address, "Saved name", "SBC", CodecRequest(CodecId.Legacy(0), 0), true, 1)

    private fun committed(vararg addresses: String) =
        ProfileObservation(ProfileFacts(addresses.map(::profile), paused = false))

    private fun LibraryState.orderedAddresses() = libraryDevices.map { it.key.address }

    @Test
    fun combinesSavedContentByAddressWithoutAdmittingAssociations() {
        val state = LibraryState(
            connection = screen(),
            profiles = committed(first.lowercase(), second),
            data = ManagementData(associations = listOf(OwnAssociation(7, "AA:BB:CC:DD:EE:04", "Associated"))),
            volume = AbsoluteVolumeWork.Preferences(records = mapOf(first to "Old name", third to null)),
        )

        assertEquals(setOf(first, second, third), state.orderedAddresses().toSet())
        val both = checkNotNull(state.detail(DeviceKey(first)))
        assertEquals("Saved name", both.name)
        assertEquals("Renamed", both.preferenceName)
        assertEquals(profile(first.lowercase()), both.saved)
        assertTrue(both.volumeDisabled)
        assertFalse(checkNotNull(state.detail(DeviceKey(second))).volumeDisabled)
        val preferenceOnly = checkNotNull(state.detail(DeviceKey(third)))
        assertNull(preferenceOnly.saved)
        assertNull(preferenceOnly.name)
        assertNull(preferenceOnly.connected)
    }

    @Test
    fun pendingVolumeEditsHoldNavigationWithoutChangingCommittedListMembership() {
        val key = DeviceKey(first)
        val state = LibraryState(
            profiles = emptyProfiles,
            volume = emptyVolume.copy(edits = mapOf(first to true)),
        )
        assertTrue(state.libraryDevices.isEmpty())
        assertFalse(state.hasSavedContent(key))
        assertFalse(state.shouldReturnToLibrary(key))
        assertTrue(state.shouldReturnToLibrary(DeviceKey(second)))

        val saved = state.copy(volume = AbsoluteVolumeWork.Preferences(records = mapOf(first to "Headphones")))
        assertEquals("Headphones", saved.detail(key)?.name)
        assertFalse(saved.shouldReturnToLibrary(key))

        val removing = saved.copy(volume = saved.volume.copy(edits = mapOf(first to false)))
        assertEquals(listOf(first), removing.orderedAddresses())
        assertTrue(removing.hasSavedContent(key))
        assertFalse(removing.shouldReturnToLibrary(key))

        val removed = removing.copy(volume = emptyVolume)
        assertFalse(removed.hasSavedContent(key))
        assertTrue(removed.shouldReturnToLibrary(key))
    }

    @Test
    fun onlyTwoKnownEmptySourcesAllowAutomaticReturn() {
        val key = DeviceKey(first)
        val removed = LibraryState(profiles = emptyProfiles, volume = emptyVolume)
        assertTrue(removed.shouldReturnToLibrary(key))
        assertFalse(removed.copy(profiles = ProfileObservation()).shouldReturnToLibrary(key))
        assertFalse(removed.copy(profiles = ProfileObservation(readFailed = true)).shouldReturnToLibrary(key))
        assertFalse(removed.copy(volume = AbsoluteVolumeWork.Preferences()).shouldReturnToLibrary(key))
        assertFalse(removed.copy(volume = AbsoluteVolumeWork.Preferences(readFailed = true)).shouldReturnToLibrary(key))
    }

    @Test
    fun associationPresenceIsIndependentOfSavedContentAndReadFailures() {
        val key = DeviceKey(first, associationId = 7)
        val state = LibraryState(
            data = ManagementData(),
            profiles = committed(first),
            volume = AbsoluteVolumeWork.Preferences(readFailed = true),
        )
        assertEquals(AssociationStatus.MISSING, state.associationStatus(key))
        assertEquals(profile(first), state.detail(key)?.saved)
        assertFalse(state.shouldReturnToLibrary(key))
        assertEquals(AssociationStatus.UNAVAILABLE, state.copy(
            data = ManagementData(associationError = "Unavailable"),
        ).associationStatus(key))

        val associated = state.copy(
            data = ManagementData(associations = listOf(OwnAssociation(7, first, null))),
            profiles = emptyProfiles, volume = emptyVolume,
        )
        assertEquals(AssociationStatus.PRESENT, associated.associationStatus(key))
        assertEquals(key, associated.detail(key)?.key)
        assertTrue(associated.libraryDevices.isEmpty())
        assertTrue(associated.shouldReturnToLibrary(DeviceKey(first)))
        assertFalse(associated.shouldReturnToLibrary(key))
    }

    @Test
    fun codecSaveHoldsTheDetailAfterVolumeRemovalUntilItsOutcomeIsKnown() {
        val submission = SubmissionFeedback(
            id = 1, first, profile(first).request,
            SubmissionIntent(applies = false, profile = SubmissionIntent.ProfileUpdate.SAVE_TARGET),
            SubmissionFeedback.Status.RUNNING,
        )
        val connection = screen().copy(submissionFeedback = submission)
        val state = LibraryState(connection = connection, profiles = emptyProfiles, volume = emptyVolume)
        assertTrue(state.libraryDevices.isEmpty())
        assertTrue(state.shouldReturnToLibrary(DeviceKey(second)))
        val key = DeviceKey(first)
        assertFalse(state.shouldReturnToLibrary(key))

        val done = state.copy(connection = connection.copy(submissionFeedback = null))
        assertTrue(done.shouldReturnToLibrary(key))
        val committedSave = done.copy(profiles = committed(first))
        assertTrue(committedSave.hasSavedContent(key))
        assertFalse(committedSave.shouldReturnToLibrary(key))
        assertEquals(profile(first), committedSave.detail(key)?.saved)
    }

    private fun screen() = ScreenState(
        devices = listOf(BluetoothRepository.DeviceInfo(first, "Renamed", true)),
        selectedAddress = first, snapshot = null, busy = false, bluetoothPermission = true,
        accessMode = ScreenState.AccessMode.SYSTEM, shizukuReady = false, messageId = 0,
        operationFailure = ScreenState.OperationFailure.NONE, detail = "", editorRevision = 0,
        savePending = false, submissionFeedback = null,
    )
}
