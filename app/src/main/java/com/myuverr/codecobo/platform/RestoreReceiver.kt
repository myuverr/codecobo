// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.myuverr.codecobo.core.WriteArbiter

/** The receipt deadline covers queued database work and connection discovery. */
class RestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val receipt = if (intent.action == BluetoothRepository.ActiveDeviceChanged) null else {
            val pending = goAsync()
            DeviceConnectionChecks.Completion(context) { pending?.finish() }
        }
        try {
            AbsoluteVolumeControl.get(context).bluetoothEvent(intent, manifest = true)
        } catch (error: RuntimeException) {
            RestoreTrace.failure(context, "", "absolute_volume", "volume.event_failed", error)
        } catch (error: LinkageError) {
            RestoreTrace.failure(context, "", "absolute_volume", "volume.event_failed", error)
        }
        if (receipt == null) return
        val store = ProfileStore(context)
        val id = receipt.id
        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
        if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
            (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF)) {
            RestoreService.cancelCodecWork()
        }
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            intent.action == BluetoothAdapter.ACTION_STATE_CHANGED && state in
                setOf(BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_TURNING_ON, BluetoothAdapter.STATE_ON)) {
            // Foreground startup must not wait behind the profile database queue.
            StatusNotifications.ensureRunning(context)
        }
        val accepted = store.execute {
            var delegated = false
            try {
                if (!receipt.isExpired) delegated = receive(context, intent, store, receipt)
            } catch (error: RuntimeException) {
                RestoreTrace.failure(context, id, "system_broadcast", "system.event_failed", error)
                WriteArbiter.SHARED.cancelAutomatic()
                store.backgroundError("Connection event failed; restore not started: " + error)
            } finally {
                RestoreTrace.event(context, id, "system_broadcast", "system.handler_finished",
                    "receipt_delegated=$delegated")
                if (!delegated) receipt.run()
            }
        }
        if (!accepted) receipt.run()
    }

    private fun receive(
        context: Context, intent: Intent, store: ProfileStore, receipt: DeviceConnectionChecks.Completion,
    ): Boolean {
        val id = receipt.id
        // A2DP receipts gate dispatch; CDM additionally carries its own deadline through claim.
        fun restore(address: String?, source: String, session: Long = -1) =
            RestoreService.requestCheck(context, address, source, id, session,
                receipt.probeVersion) { !receipt.isExpired }
        when (intent.action) {
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return false
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (state !in BluetoothProfile.STATE_DISCONNECTED..BluetoothProfile.STATE_DISCONNECTING) return false
                val address = ProfileStore.address(device.address) ?: return false
                RestoreTrace.event(context, id, "a2dp_broadcast", "connection.a2dp_event", "device=$address state=$state")
                val connected = state == BluetoothProfile.STATE_CONNECTED
                val (session, recorded) = store.recordConnection(address, connected) { !receipt.isExpired }
                RestoreTrace.event(context, id, "a2dp_broadcast", "connection.session_recorded", "session=$session")
                if (connected && session != 0L) {
                    fun recheckCommitted() {
                        if (recorded && receipt.isExpired)
                            DevicePresenceService.connectionCommitted(address, session, receipt.probeVersion)
                    }
                    // Expiry can fall anywhere up to dispatch, including the pending-session lookup.
                    if (receipt.isExpired) recheckCommitted()
                    else restore(address, "a2dp_broadcast", session).thenAccept { dispatched ->
                        if (!dispatched) recheckCommitted()
                    }
                }
                if (receipt.isExpired) return false
                if (StatusNotifications.enabled(context) &&
                    (connected || state == BluetoothProfile.STATE_DISCONNECTED)) {
                    DeviceConnectionChecks.requestWithReceipt(context, address, connected,
                        false, "a2dp_status_broadcast", receipt) { true }
                    return true
                }
            }
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                RestoreTrace.event(context, id, "bluetooth_broadcast", "bluetooth.state_changed", "state=$state")
                if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    store.resetConnections()
                } else if (state == BluetoothAdapter.STATE_ON && !receipt.isExpired) {
                    restore(null, "bluetooth_enabled_broadcast")
                }
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                RestoreTrace.event(context, id, "boot_broadcast", "system.event_received", "")
                if (!VendorModeStore(context).bootAutoStart()) {
                    RestoreTrace.event(context, id, "boot_broadcast", "restore.not_requested",
                        "reason=auto_start_disabled")
                    return false
                }
                store.resetConnections()
                DevicePresence.sync(context, true)
                if (!receipt.isExpired) restore(null, "boot_broadcast")
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                RestoreTrace.event(context, id, "package_replaced_broadcast", "system.event_received", "")
                DevicePresence.sync(context, true)
                if (!receipt.isExpired) restore(null, "package_replaced_broadcast")
            }
        }
        return false
    }
}
