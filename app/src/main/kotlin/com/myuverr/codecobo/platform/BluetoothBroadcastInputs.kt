// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Intent

internal val Intent.bluetoothDevice: BluetoothDevice?
    get() = getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)

internal val Intent.adapterStateCode: Int
    get() = getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)

internal val Intent.a2dpStateCode: Int
    get() = getIntExtra(BluetoothProfile.EXTRA_STATE, -1)

internal enum class AdapterState(private val code: Int) {
    OFF(BluetoothAdapter.STATE_OFF), TURNING_ON(BluetoothAdapter.STATE_TURNING_ON),
    ON(BluetoothAdapter.STATE_ON), TURNING_OFF(BluetoothAdapter.STATE_TURNING_OFF);

    companion object {
        fun from(code: Int): AdapterState? = entries.firstOrNull { it.code == code }
    }
}

internal enum class A2dpState(private val code: Int) {
    DISCONNECTED(BluetoothProfile.STATE_DISCONNECTED), CONNECTING(BluetoothProfile.STATE_CONNECTING),
    CONNECTED(BluetoothProfile.STATE_CONNECTED), DISCONNECTING(BluetoothProfile.STATE_DISCONNECTING);

    companion object {
        fun from(code: Int): A2dpState? = entries.firstOrNull { it.code == code }
    }
}
