// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.myuverr.codecobo.core.OppLinkReassembler
import com.myuverr.codecobo.core.OppProtocol
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Vendor control channel for OPPO/OnePlus earbuds.
 *
 * The earbud Hi-Res mode is a device-side switch that the phone's Bluetooth settings cannot reach on
 * a non-vendor phone, so it is addressed the way the vendor companion app addresses it: over a vendor
 * GATT service. That service UUID is per model, so the service is located by its write and notify
 * characteristics rather than by a fixed UUID.
 */
@SuppressLint("MissingPermission")
internal class OppEarbudControl(context: Context) {
    /** [lines] is diagnostic text; one line per journal entry keeps each within the journal limit. */
    data class Report(val ok: Boolean, val lines: List<String>)

    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val sequences = AtomicInteger(0)

    fun setHiRes(address: String, enabled: Boolean): Report = exchange(
        address, "set_hires", OppProtocol.CMD_SET_SWITCH_FEATURE,
        OppProtocol.setSwitchFeaturePayload(OppProtocol.FEATURE_HIGH_TONE_QUALITY, enabled),
    )

    fun readHiRes(address: String): Report = exchange(
        address, "get_hires", OppProtocol.CMD_GET_SWITCH_FEATURE,
        OppProtocol.getSwitchFeaturePayload(OppProtocol.FEATURE_HIGH_TONE_QUALITY),
    )

    private fun exchange(address: String, label: String, command: Int, payload: ByteArray): Report {
        val lines = mutableListOf<String>()
        val adapter = adapter ?: return Report(false, listOf("$label failed: no_adapter"))
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            return Report(false, listOf("$label failed: bad_address"))
        }
        val session = Session()
        @Suppress("DEPRECATION") // The vendor app connects with a transport only; keep the same link parameters.
        val gatt = device.connectGatt(app, false, session.callback, BluetoothDevice.TRANSPORT_LE)
            ?: return Report(false, listOf("$label failed: connect_refused"))
        try {
            lines += "$label connecting transport=LE"
            if (!session.pump({ session.services != null })) {
                return Report(false, lines + session.notes())
            }
            val services = session.services.orEmpty()
            for (service in services) {
                lines += "service ${service.uuid}"
                for (characteristic in service.characteristics) {
                    lines += "char ${characteristic.uuid} properties=0x" +
                        characteristic.properties.toString(16) + " writeType=" + characteristic.writeType
                }
            }
            val write = services.firstNotNullOfOrNull { it.getCharacteristic(WRITE_UUID) }
                ?: return Report(false, lines + "no_vendor_write_characteristic $WRITE_UUID")
            val notify = services.firstNotNullOfOrNull { it.getCharacteristic(NOTIFY_UUID) }
            if (notify == null) {
                lines += "no_vendor_notify_characteristic $NOTIFY_UUID; responses stay unread"
            } else {
                gatt.setCharacteristicNotification(notify, true)
                // The vendor app waits for the local notification to register before writing the descriptor.
                Thread.sleep(NOTIFICATION_SETTLE_MS)
                val descriptor = notify.getDescriptor(CCCD_UUID)
                if (descriptor == null) {
                    lines += "cccd_descriptor_missing $CCCD_UUID"
                } else {
                    lines += "cccd_write=" +
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    session.pump({ session.descriptorStatus != null }, RESPONSE_WINDOW_MS)
                }
            }
            val sequence = sequences.getAndUpdate { (it + 1) and 0xFF }
            val frame = OppProtocol.frame(command, sequence, payload)
            lines += "write=" + gatt.writeCharacteristic(write, frame, write.writeType) +
                " writeType=" + write.writeType + " frame=" + OppProtocol.hex(frame)
            session.pump({ session.writeStatus != null }, RESPONSE_WINDOW_MS)
            val key = OppProtocol.key(command, sequence)
            session.pump({ session.packets.any { it.key == key } }, RESPONSE_WINDOW_MS)
            lines += "write_status=${session.writeStatus} matched_response=${session.packets.any { it.key == key }}"
            lines += session.notes()
            return Report(session.writeStatus == BluetoothGatt.GATT_SUCCESS, lines)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Report(false, lines + "$label interrupted")
        } finally {
            try {
                gatt.disconnect()
            } catch (_: RuntimeException) {
                // A client that already lost its permission must not hide the report.
            }
            gatt.close()
        }
    }

    private class Session {
        private sealed interface Event {
            data class Connection(val status: Int, val state: Int) : Event
            data class Services(val status: Int, val services: List<BluetoothGattService>) : Event
            data class DescriptorWritten(val status: Int) : Event
            data class CharacteristicWritten(val status: Int) : Event
            data class Notification(val value: ByteArray) : Event
        }

        private val events = LinkedBlockingQueue<Event>()
        private val reassembler = OppLinkReassembler()
        private val observations = mutableListOf<String>()
        private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SESSION_TIMEOUT_MS)
        private var failure: String? = null

        val packets = mutableListOf<OppProtocol.Packet>()
        var services: List<BluetoothGattService>? = null
            private set
        var descriptorStatus: Int? = null
            private set
        var writeStatus: Int? = null
            private set

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                events.offer(Event.Connection(status, newState))
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                events.offer(Event.Services(status, gatt.services.orEmpty()))
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                events.offer(Event.DescriptorWritten(status))
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                events.offer(Event.CharacteristicWritten(status))
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                events.offer(Event.Notification(value))
            }
        }

        /** Runs until [stop] holds or [windowMillis] elapses; false means the session stopped early. */
        fun pump(stop: () -> Boolean, windowMillis: Long = SESSION_TIMEOUT_MS): Boolean {
            val limit = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(windowMillis))
            while (!stop()) {
                val remaining = limit - System.nanoTime()
                val event = if (remaining <= 0) null else events.poll(remaining, TimeUnit.NANOSECONDS)
                if (event == null) {
                    failure = failure ?: "timeout"
                    return false
                }
                handle(event)
                if (failure != null) return false
            }
            return true
        }

        fun notes(): List<String> = buildList {
            failure?.let { add("failure=$it") }
            addAll(observations)
            for (packet in packets) {
                add("packet cmd=0x" + packet.command.toString(16) + " seq=" + packet.sequence +
                    " payload=" + OppProtocol.hex(packet.payload))
            }
        }

        private fun handle(event: Event) = when (event) {
            is Event.Connection -> if (event.state != BluetoothProfile.STATE_CONNECTED ||
                event.status != BluetoothGatt.GATT_SUCCESS
            ) {
                failure = "connection status=${event.status} state=${event.state}"
            } else {
                observations += "connected"
            }
            is Event.Services -> if (event.status == BluetoothGatt.GATT_SUCCESS) {
                services = event.services
            } else {
                failure = "discovery status=${event.status}"
            }
            is Event.DescriptorWritten -> {
                descriptorStatus = event.status
                observations += "cccd_written status=${event.status}"
            }
            is Event.CharacteristicWritten -> {
                writeStatus = event.status
                observations += "characteristic_written status=${event.status}"
            }
            is Event.Notification -> {
                observations += "notification=" + OppProtocol.hex(event.value)
                for (packet in reassembler.feed(event.value)) packets += packet
            }
        }
    }

    private companion object {
        const val SESSION_TIMEOUT_MS = 15_000L
        const val RESPONSE_WINDOW_MS = 3_000L
        const val NOTIFICATION_SETTLE_MS = 100L
        val WRITE_UUID: UUID = UUID.fromString("0100079A-D102-11E1-9B23-00025B00A5A5")
        val NOTIFY_UUID: UUID = UUID.fromString("0200079A-D102-11E1-9B23-00025B00A5A5")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    }
}
