// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager

internal object BackgroundStatus {
    enum class BluetoothReadiness { READY, PERMISSION_MISSING, ADAPTER_UNAVAILABLE, DISABLED, READ_FAILED }

    fun hasNearbyPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    data class AdapterObservation(val present: Boolean, val enabled: Boolean?)

    fun observeAdapter(context: Context, nearby: Boolean): AdapterObservation {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        return AdapterObservation(adapter != null, if (nearby) adapter?.isEnabled else null)
    }

    fun bluetoothReadiness(context: Context): BluetoothReadiness {
        if (!hasNearbyPermission(context)) return BluetoothReadiness.PERMISSION_MISSING
        return try {
            val adapter = observeAdapter(context, nearby = true)
            when (adapter.enabled) {
                null -> BluetoothReadiness.ADAPTER_UNAVAILABLE
                true -> BluetoothReadiness.READY
                false -> BluetoothReadiness.DISABLED
            }
        } catch (_: RuntimeException) {
            BluetoothReadiness.READ_FAILED
        }
    }
}
