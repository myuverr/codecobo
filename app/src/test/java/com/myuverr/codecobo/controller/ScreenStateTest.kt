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
        accessMode = ScreenState.AccessMode.SYSTEM, shizukuReady = false, messageId = 0,
        operationFailure = ScreenState.OperationFailure.NONE, detail = "", editorRevision = 0,
        savePending = false, submissionFeedback = null, probeAssociated = true,
    )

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
