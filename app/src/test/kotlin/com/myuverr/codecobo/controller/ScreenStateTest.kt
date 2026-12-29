// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.aac44State
import com.myuverr.codecobo.platform.BluetoothRepository.DeviceInfo
import com.myuverr.codecobo.platform.BluetoothRepository.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenStateTest {
    private val lhdc = CodecCapability(CodecId.Extended(0x4C33053AFFL), 1, 1, 2)
    private val first = DeviceInfo("AA:AA:AA:AA:AA:AA", "Headphones", true)
    private val second = DeviceInfo("BB:BB:BB:BB:BB:BB", "Headphones", false)
    private val screen = ScreenState(
        devices = listOf(first, second), selectedAddress = first.address,
        snapshot = Snapshot(aac44State, listOf(lhdc)), busy = false, bluetoothPermission = true,
        shizukuRequested = false, shizukuReady = false, messageId = 0,
        operationFailure = ScreenState.OperationFailure.NONE, detail = "", editorRevision = 0,
        savePending = false, submissionFeedback = null, probeAssociated = true,
    )

    @Test fun associationUsesOnlyTheEffectiveConnectedSelectionNotTheCodecRead() {
        val noCodecRead = screen.copy(snapshot = null, shizukuRequested = true, shizukuReady = false)
        assertEquals(first.address, noCodecRead.connectedSelection)
        assertEquals(second.address, noCodecRead.copy(selectedAddress = second.address).connectedSelection)
        assertEquals(null, noCodecRead.copy(selectedAddress = null).connectedSelection)
        assertEquals(null, noCodecRead.copy(devices = listOf(second)).connectedSelection)
        assertEquals(null, noCodecRead.copy(bluetoothPermission = false).connectedSelection)
    }

    @Test fun unavailableShizukuDoesNotBlockSystemOperationsForAnAssociatedDevice() {
        val unavailable = screen.copy(shizukuRequested = true, shizukuReady = false)
        assertEquals(true, unavailable.canEdit)
        assertEquals(ProbeReadiness.READY, unavailable.probeReadiness(first.address))
    }

    @Test fun probeAssociationUsesTheSelectedModeAcrossBinderChanges() {
        val unavailable = screen.copy(shizukuRequested = true, probeAssociated = false)
        assertEquals(ProbeReadiness.ACCESS, unavailable.probeReadiness(first.address))
        assertEquals(ProbeReadiness.ASSOCIATION_REQUIRED, unavailable.copy(shizukuReady = true).probeReadiness(first.address))
        val system = unavailable.copy(shizukuRequested = false, shizukuReady = true)
        assertEquals(ProbeReadiness.ASSOCIATION_REQUIRED, system.probeReadiness(first.address))
    }

    @Test fun probeReadinessRejectsAnOldAddressEvenIfBothSameNameDevicesAreOnline() {
        assertEquals(ProbeReadiness.READY, screen.probeReadiness(first.address))
        val switched = screen.copy(selectedAddress = second.address)
        assertEquals(ProbeReadiness.UNAVAILABLE, switched.probeReadiness(first.address))
        assertEquals(ProbeReadiness.READY, switched.probeReadiness(second.address))
    }

    @Test fun probeReadinessRequiresACompleteCandidateBeforeOfferingAssociation() {
        val notAssociated = screen.copy(probeAssociated = false)
        assertEquals(ProbeReadiness.ASSOCIATION_REQUIRED, notAssociated.probeReadiness(first.address))
        assertEquals(ProbeReadiness.UNAVAILABLE,
            notAssociated.copy(snapshot = null).probeReadiness(first.address))
        val incompleteLhdc = Snapshot(aac44State, listOf(lhdc.copy(channelModeMask = 0)))
        assertEquals(ProbeReadiness.UNAVAILABLE,
            notAssociated.copy(snapshot = incompleteLhdc).probeReadiness(first.address))
    }
}
