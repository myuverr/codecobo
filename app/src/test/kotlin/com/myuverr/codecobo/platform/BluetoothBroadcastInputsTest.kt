// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BluetoothBroadcastInputsTest {
    @Test
    fun decodesA2dpTransitionsWithoutInventingAnEdgeForAnUnknownState() {
        assertEquals(A2dpState.DISCONNECTED, A2dpState.from(BluetoothProfile.STATE_DISCONNECTED))
        assertEquals(A2dpState.CONNECTING, A2dpState.from(BluetoothProfile.STATE_CONNECTING))
        assertEquals(A2dpState.CONNECTED, A2dpState.from(BluetoothProfile.STATE_CONNECTED))
        assertEquals(A2dpState.DISCONNECTING, A2dpState.from(BluetoothProfile.STATE_DISCONNECTING))
        assertNull(A2dpState.from(-1))
        assertNull(A2dpState.from(BluetoothAdapter.STATE_ON))
    }

    @Test
    fun decodesAdapterTransitionsWithoutTreatingMissingOrUnexpectedStateAsOff() {
        assertEquals(AdapterState.OFF, AdapterState.from(BluetoothAdapter.STATE_OFF))
        assertEquals(AdapterState.TURNING_ON, AdapterState.from(BluetoothAdapter.STATE_TURNING_ON))
        assertEquals(AdapterState.ON, AdapterState.from(BluetoothAdapter.STATE_ON))
        assertEquals(AdapterState.TURNING_OFF, AdapterState.from(BluetoothAdapter.STATE_TURNING_OFF))
        assertNull(AdapterState.from(-1))
        assertNull(AdapterState.from(BluetoothProfile.STATE_DISCONNECTED))
    }
}
