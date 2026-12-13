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
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.myuverr.codecobo.core.OppLinkReassembler
import com.myuverr.codecobo.core.OppProtocol
import java.util.UUID
import java.util.concurrent.CountDownLatch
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
 *
 * Every GATT callback is written to the activity log as it arrives, because a connection that never
 * delivers a callback has to be told apart from one that is merely slow.
 */
@SuppressLint("MissingPermission")
class OppEarbudControl(context: Context) {
    /** [lines] is the summary; the per-callback detail is already in the activity log. */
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
        val id = RestoreTrace.id()
        val adapter = adapter ?: return Report(false, listOf("$label failed: no_adapter"))
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            return Report(false, listOf("$label failed: bad_address"))
        }
        val session = Session(app, id)
        var gatt = session.connect(device, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) return Report(false, lines + "$label connect_refused")
        lines += "$label connecting transport=LE"
        if (!session.pump({ session.services != null }, SESSION_TIMEOUT_MS) && session.connectionEvents == 0) {
            // A connection that never reports a state change is a transport problem, not a slow one.
            lines += "$label retry transport=auto"
            session.reset()
            gatt.close()
            gatt = session.connect(device, BluetoothDevice.TRANSPORT_AUTO)
            if (gatt == null) return Report(false, lines + "$label connect_refused")
            lines += "$label connecting transport=auto"
            session.pump({ session.services != null }, SESSION_TIMEOUT_MS)
        }
        val services = session.services
        if (services == null) {
            release(gatt)
            return Report(false, lines + "$label services_unavailable")
        }
        try {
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
            return Report(session.writeStatus == BluetoothGatt.GATT_SUCCESS, lines)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Report(false, lines + "$label interrupted")
        } finally {
            release(gatt)
        }
    }

    private fun release(gatt: BluetoothGatt) {
        try {
            gatt.disconnect()
        } catch (_: RuntimeException) {
            // A client that already lost its permission must not hide the report.
        }
        gatt.close()
    }

    private class Session(private val context: Context, private val id: String) {
        private sealed interface Event {
            data class Connection(val status: Int, val state: Int) : Event
            data class Services(val status: Int, val services: List<BluetoothGattService>) : Event
            data class DescriptorWritten(val status: Int) : Event
            data class CharacteristicWritten(val status: Int) : Event
            data class Notification(val value: ByteArray) : Event
        }

        private val events = LinkedBlockingQueue<Event>()
        private val reassembler = OppLinkReassembler()
        private val started = SystemClock.elapsedRealtime()
        val packets = mutableListOf<OppProtocol.Packet>()
        private var deadline = 0L
        private var failure: String? = null
        var services: List<BluetoothGattService>? = null
            private set
        var descriptorStatus: Int? = null
            private set
        var writeStatus: Int? = null
            private set
        var connectionEvents = 0
            private set

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                log("callback connection status=$status state=$newState")
                if (newState == BluetoothProfile.STATE_CONNECTED) log("discover_services=" + gatt.discoverServices())
                events.offer(Event.Connection(status, newState))
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val found = gatt.services.orEmpty()
                log("callback services status=$status count=" + found.size)
                events.offer(Event.Services(status, found))
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                log("callback descriptor status=$status")
                events.offer(Event.DescriptorWritten(status))
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                log("callback write status=$status")
                events.offer(Event.CharacteristicWritten(status))
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                log("callback notification=" + OppProtocol.hex(value))
                events.offer(Event.Notification(value))
            }
        }

        /** Starts a connection; the callback belongs to a session that outlives this call. */
        fun connect(device: BluetoothDevice, transport: Int): BluetoothGatt? {
            deadline = SystemClock.elapsedRealtime() + SESSION_TIMEOUT_MS
            log("connect transport=$transport")
            return if (Looper.myLooper() == Looper.getMainLooper()) create(device, transport) else onMain(device, transport)
        }

        private fun create(device: BluetoothDevice, transport: Int): BluetoothGatt? = try {
            device.connectGatt(context, false, callback, transport)
        } catch (error: RuntimeException) {
            log("connect_failed " + error.javaClass.simpleName)
            null
        }

        /** The platform dispatches GATT callbacks on a looper; hand the request to a thread that has one. */
        private fun onMain(device: BluetoothDevice, transport: Int): BluetoothGatt? {
            val ready = CountDownLatch(1)
            val result = arrayOfNulls<BluetoothGatt>(1)
            main.post {
                result[0] = create(device, transport)
                ready.countDown()
            }
            return if (ready.await(CONNECT_DISPATCH_MS, TimeUnit.MILLISECONDS)) result[0] else null
        }

        /** Drops the previous attempt so a retry starts from a clean observation window. */
        fun reset() {
            events.clear()
            failure = null
            services = null
            descriptorStatus = null
            writeStatus = null
            connectionEvents = 0
            deadline = SystemClock.elapsedRealtime() + SESSION_TIMEOUT_MS
        }

        /** Runs until [stop] holds or [windowMillis] elapses; false means the window closed early. */
        fun pump(stop: () -> Boolean, windowMillis: Long): Boolean {
            val limit = minOf(deadline, SystemClock.elapsedRealtime() + windowMillis)
            while (!stop()) {
                val remaining = limit - SystemClock.elapsedRealtime()
                val event = if (remaining <= 0) null else events.poll(remaining, TimeUnit.MILLISECONDS)
                if (event == null) {
                    failure = failure ?: "timeout"
                    log("window_closed failure=$failure")
                    return false
                }
                handle(event)
                if (failure != null) return false
            }
            return true
        }

        private fun handle(event: Event) {
            when (event) {
                is Event.Connection -> {
                    connectionEvents++
                    if (event.state != BluetoothProfile.STATE_CONNECTED || event.status != BluetoothGatt.GATT_SUCCESS) {
                        failure = "connection status=${event.status} state=${event.state}"
                    }
                }
                is Event.Services -> if (event.status == BluetoothGatt.GATT_SUCCESS) {
                    services = event.services
                } else {
                    failure = "discovery status=${event.status}"
                }
                is Event.DescriptorWritten -> descriptorStatus = event.status
                is Event.CharacteristicWritten -> writeStatus = event.status
                is Event.Notification -> for (packet in reassembler.feed(event.value)) packets += packet
            }
        }

        private fun log(text: String) = RestoreTrace.event(context, id, "vendor", "gatt",
            "t=" + (SystemClock.elapsedRealtime() - started) + " " + text)
    }

    private companion object {
        const val SESSION_TIMEOUT_MS = 20_000L
        const val RESPONSE_WINDOW_MS = 3_000L
        const val NOTIFICATION_SETTLE_MS = 100L
        const val CONNECT_DISPATCH_MS = 5_000L
        val main = Handler(Looper.getMainLooper())
        val WRITE_UUID: UUID = UUID.fromString("0100079A-D102-11E1-9B23-00025B00A5A5")
        val NOTIFY_UUID: UUID = UUID.fromString("0200079A-D102-11E1-9B23-00025B00A5A5")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    }
}
