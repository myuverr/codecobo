// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.v5Tag
import com.myuverr.codecobo.core.withLhdcTag
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier
import org.lsposed.hiddenapibypass.HiddenApiBypass

@SuppressLint("MissingPermission")
class BluetoothRepository(context: Context, private val changed: Runnable) : AutoCloseable {
    data class DeviceInfo(val address: String, val name: String, val active: Boolean)

    class Snapshot internal constructor(
        val actual: CodecState,
        val capabilities: List<CodecCapability>,
        /** True when this is a previously reported state rather than a current observation. */
        val lastKnown: Boolean = false,
    )

    private data class Cached(val generation: Long, val status: BluetoothCodecStatus, val receivedAtNanos: Long)
    private data class StatusRead(
        val status: BluetoothCodecStatus,
        val receivedAtNanos: Long? = null,
        /** True when only a stale report was available. */
        val superseded: Boolean = false,
    )
    private data class KnownTag(val generation: Long, val id: CodecId, val tag: Long)
    private data class ConnectionHint(val state: Int, val receivedAt: Long)

    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private val broadcasts = ConcurrentHashMap<String, Cached>()
    private val readFloor = ConcurrentHashMap<String, Long>()
    private val v5Tags = ConcurrentHashMap<String, KnownTag>()
    private val connectionStates = ConcurrentHashMap<String, ConnectionHint>()
    private val connections = AtomicLong()
    private val activity = AtomicLong()
    val connectionGeneration: Long get() = connections.get()
    // Activity changes invalidate observations, not connection-bound save transactions.
    val activityGeneration: Long get() = activity.get()

    private var activityAddress: String? = null
    private var activityReported = false
    @Volatile private var proxy: BluetoothA2dp? = null
    @Volatile private var closed = false
    private var binding = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val address = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)?.address
            when (intent.action) {
                CodecChanged -> if (address != null) {
                    val status = intent.getParcelableExtra(BluetoothCodecStatus.EXTRA_CODEC_STATUS, BluetoothCodecStatus::class.java)
                    if (status?.codecConfig != null) {
                        broadcasts[address] = Cached(connectionGeneration, status, SystemClock.elapsedRealtimeNanos())
                    }
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    invalidateConnection(null)
                    if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON) bind()
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> if (address != null) {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state != BluetoothProfile.STATE_CONNECTED) broadcasts.remove(address)
                    connectionStates[address] = ConnectionHint(state, SystemClock.elapsedRealtime())
                    invalidateConnection(address)
                }
                ActiveDeviceChanged -> if (!activityReported || activityAddress != address) {
                    activityReported = true
                    activityAddress = address
                    activity.incrementAndGet()
                }
            }
            notifyChanged()
        }
    }

    init {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(CodecChanged)
            addAction(ActiveDeviceChanged)
        }
        // Bluetooth broadcasts come from another process.
        app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
    }

    fun disconnectedHint(address: String): Boolean {
        val hint = connectionStates[address] ?: return false
        return SystemClock.elapsedRealtime() - hint.receivedAt in 0..1_000 &&
            (hint.state == BluetoothProfile.STATE_DISCONNECTED || hint.state == BluetoothProfile.STATE_DISCONNECTING)
    }

    fun refreshAfterRestore(generation: Long) {
        if (generation == connectionGeneration) notifyChanged()
    }

    private fun invalidateConnection(address: String?) {
        if (address == null) {
            broadcasts.clear()
            readFloor.clear()
            v5Tags.clear()
        } else {
            readFloor.remove(address)
            v5Tags.remove(address)
        }
        connections.incrementAndGet()
    }

    private fun notifyChanged() {
        main.post { if (!closed) changed.run() }
    }

    fun hasPermission(): Boolean =
        app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun enabled(): Boolean = hasPermission() && adapter?.isEnabled == true

    fun bind() {
        val adapter = adapter ?: return
        if (closed || binding || proxy != null || !enabled()) return
        binding = true
        val requested = adapter.getProfileProxy(app, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
                binding = false
                if (closed) {
                    adapter.closeProfileProxy(profile, service)
                    return
                }
                proxy = service as BluetoothA2dp
                notifyChanged()
            }

            override fun onServiceDisconnected(profile: Int) {
                proxy = null
                binding = false
                invalidateConnection(null)
                notifyChanged()
            }
        }, BluetoothProfile.A2DP)
        if (!requested) binding = false
    }

    @Throws(Exception::class)
    fun devices(): List<DeviceInfo> {
        val proxy = requireProxy()
        val active = activeAddress(proxy)
        return proxy.connectedDevices.map { device ->
            DeviceInfo(device.address,
                device.name?.takeUnless(String::isBlank) ?: app.getString(R.string.notification_unnamed_device),
                device.address == active)
        }
    }

    private fun activeAddress(proxy: BluetoothA2dp): String? = try {
        (HiddenApiBypass.invoke(BluetoothA2dp::class.java, proxy, "getActiveDevice") as BluetoothDevice?)?.address
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    } catch (_: LinkageError) {
        null
    }

    @Throws(Exception::class)
    fun connected(address: String): Boolean = requireProxy().isConnected(address)

    private fun BluetoothA2dp.isConnected(address: String): Boolean =
        connectedDevices.any { it.address == address }

    /** The latest report of this connection. */
    @Throws(Exception::class)
    fun read(address: String): Snapshot = readSnapshot(address)

    internal fun readForDisplay(address: String): Snapshot = readSnapshot(address, allowSuperseded = true)

    internal fun lastReported(address: String): Snapshot? =
        broadcasts[address]?.status?.let { snapshot(it, lastKnown = true) }

    private fun readBack(address: String): CodecState =
        readSnapshot(address, notBefore = readFloor[address] ?: 0).actual

    private fun readSnapshot(address: String, notBefore: Long = 0, allowSuperseded: Boolean = false): Snapshot {
        val generation = connectionGeneration
        val read = status(address, notBefore, allowSuperseded)
        return snapshot(read.status, lastKnown = read.superseded).also {
            if (!read.superseded) rememberTag(address, generation, it.actual)
        }
    }

    private fun snapshot(status: BluetoothCodecStatus, lastKnown: Boolean): Snapshot {
        val config = status.requireActual()
        val candidates = A2dpCodecs.candidates(status)
        return Snapshot(A2dpCodecs.state(config), candidates.map { it.capability }, lastKnown)
    }

    private fun rememberTag(address: String, generation: Long, actual: CodecState) {
        val id = actual.id ?: return
        if (generation != connectionGeneration) return
        val tag = actual.v5Tag ?: return
        v5Tags[address] = KnownTag(generation, id.key, tag)
    }

    /**
     * Prefers a live query. Without one, the latest report of this connection is still the system's
     * current configuration: every codec change is broadcast, so age alone does not invalidate it.
     * Only a report received at or before [notBefore] is not a new observation.
     */
    private fun status(address: String, notBefore: Long = 0, allowSuperseded: Boolean = false): StatusRead {
        val proxy = requireProxy()
        check(proxy.isConnected(address)) { "Device disconnected" }
        val failure = try {
            val result = HiddenApiBypass.invoke(
                BluetoothA2dp::class.java, proxy, "getCodecStatus", device(address),
            ) as BluetoothCodecStatus?
            if (result?.codecConfig != null) return StatusRead(result)
            IllegalStateException("Bluetooth service has not returned codec status")
        } catch (error: ReflectiveOperationException) {
            error
        } catch (error: RuntimeException) {
            error
        } catch (error: LinkageError) {
            IllegalStateException("Platform codec query unavailable", error)
        }
        val cached = broadcasts[address]
        if (cached?.status?.codecConfig != null) {
            val current = isCurrentCodecReport(cached.generation, connectionGeneration, cached.receivedAtNanos, notBefore)
            if (current || allowSuperseded) {
                return StatusRead(cached.status, cached.receivedAtNanos, superseded = !current)
            }
        }
        throw failure
    }

    fun operation(address: String, current: BooleanSupplier): ApplyEngine.Device = object : ApplyEngine.Device {
        override fun connected() = this@BluetoothRepository.connected(address)

        override fun sessionLhdcTag(id: CodecId): Long? = v5Tags[address]
            ?.takeIf { it.generation == connectionGeneration && it.id == id.key }?.tag

        override fun write(request: CodecRequest): CodecRequest? {
            // Candidates may come from the latest report of this connection even when it predates an
            // earlier write; only a report newer than that write is a new tag observation.
            val fresh = status(address)
            val actual = A2dpCodecs.state(fresh.status.requireActual())
            val submitted = if (fresh.receivedAtNanos?.let { it <= (readFloor[address] ?: 0) } == true)
                request else request.withLhdcTag(actual)
            val config = A2dpCodecs.preference(submitted, actual, A2dpCodecs.candidates(fresh.status)) ?: return null
            // The query may have blocked across reconnect or cancellation.
            check(current.asBoolean) { "Save request or connection is no longer current" }
            readFloor[address] = SystemClock.elapsedRealtimeNanos()
            HiddenApiBypass.invoke(BluetoothA2dp::class.java, requireProxy(), "setCodecConfigPreference", device(address), config)
            return submitted
        }

        override fun read(): CodecState {
            val generation = connectionGeneration
            val status = status(address).status
            return A2dpCodecs.state(status.requireActual()).also { rememberTag(address, generation, it) }
        }

        override fun readBack(): CodecState = this@BluetoothRepository.readBack(address)
    }

    private fun BluetoothCodecStatus.requireActual(): BluetoothCodecConfig =
        checkNotNull(codecConfig) { "Current codec unknown" }

    private fun device(address: String): BluetoothDevice = checkNotNull(adapter).getRemoteDevice(address)

    private fun requireProxy(): BluetoothA2dp {
        if (!hasPermission()) throw SecurityException("Nearby devices permission required")
        check(adapter != null) { "No Bluetooth adapter" }
        check(adapter.isEnabled) { "Bluetooth is disabled" }
        return checkNotNull(proxy) { "Waiting for A2DP service" }
    }

    override fun close() {
        closed = true
        app.unregisterReceiver(receiver)
        broadcasts.clear()
        readFloor.clear()
        v5Tags.clear()
        connectionStates.clear()
        val service = proxy
        proxy = null
        if (service != null) adapter?.closeProfileProxy(BluetoothProfile.A2DP, service)
    }

    private companion object {
        const val CodecChanged = "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"
        const val ActiveDeviceChanged = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"
    }
}

/** A report is current only when it belongs to this connection and postdates [notBefore]. */
internal fun isCurrentCodecReport(
    reportGeneration: Long,
    currentGeneration: Long,
    receivedAt: Long,
    notBefore: Long,
): Boolean = reportGeneration == currentGeneration && receivedAt > notBefore
