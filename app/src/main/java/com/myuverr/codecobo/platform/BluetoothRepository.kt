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
        internal val actualConfig: BluetoothCodecConfig? = null,
        internal val candidateConfigs: Map<CodecId, BluetoothCodecConfig> = emptyMap(),
    )

    private data class Cached(val status: BluetoothCodecStatus, val receivedAt: Long)
    private data class ConnectionHint(val state: Int, val receivedAt: Long)

    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private val broadcasts = ConcurrentHashMap<String, Cached>()
    private val readFloor = ConcurrentHashMap<String, Long>()
    private val automaticRestores = mutableMapOf<String, Long>()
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
                    if (status != null) broadcasts[address] = Cached(status, SystemClock.elapsedRealtime())
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    invalidateConnection(null)
                    if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON) bind()
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> if (address != null) {
                    invalidateConnection(address)
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothAdapter.ERROR)
                    connectionStates[address] = ConnectionHint(state, SystemClock.elapsedRealtime())
                    if (state != BluetoothProfile.STATE_CONNECTED) broadcasts.remove(address)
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

    fun automaticRestoreGeneration(address: String?): Long? = synchronized(automaticRestores) {
        if (closed) null else automaticRestores[address]
    }

    /** Ends connection initialization; this does not imply restore success. */
    fun automaticRestoreFinished(address: String, generation: Long) {
        synchronized(automaticRestores) {
            if (closed || generation != connectionGeneration || automaticRestores.putIfAbsent(address, generation) != null) return
        }
        notifyChanged()
    }

    private fun invalidateConnection(address: String?) {
        if (address == null) {
            broadcasts.clear()
            readFloor.clear()
        }
        // Invalidation and completion publication must not cross each other.
        synchronized(automaticRestores) {
            connections.incrementAndGet()
            if (address == null) automaticRestores.clear() else automaticRestores.remove(address)
        }
        if (address != null) readFloor.remove(address)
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

    @Throws(Exception::class)
    fun read(address: String): Snapshot {
        val status = status(address, readFloor[address] ?: 0)
        val config = status.requireActual()
        val candidates = A2dpCodecs.candidates(status)
        return Snapshot(A2dpCodecs.state(config), candidates.map { it.capability }, config,
            candidates.distinctBy { it.capability.id.key }.associate { it.capability.id.key to it.config })
    }

    private fun status(address: String, notBefore: Long): BluetoothCodecStatus {
        val proxy = requireProxy()
        check(proxy.isConnected(address)) { "Device disconnected" }
        val failure = try {
            val result = HiddenApiBypass.invoke(
                BluetoothA2dp::class.java, proxy, "getCodecStatus", device(address),
            ) as BluetoothCodecStatus?
            if (result?.codecConfig != null) return result
            IllegalStateException("Bluetooth service has not returned codec status")
        } catch (error: ReflectiveOperationException) {
            error
        } catch (error: RuntimeException) {
            error
        } catch (error: LinkageError) {
            IllegalStateException("Platform codec query unavailable", error)
        }
        val cached = broadcasts[address]
        if (cached != null && cached.receivedAt >= notBefore &&
            SystemClock.elapsedRealtime() - cached.receivedAt <= 10_000) return cached.status
        throw failure
    }

    fun operation(address: String, current: BooleanSupplier): ApplyEngine.Device = object : ApplyEngine.Device {
        private var submittedAt = 0L

        override fun connected() = this@BluetoothRepository.connected(address)

        override fun write(request: CodecRequest) {
            val fresh = status(address, 0)
            val config = A2dpCodecs.preference(request, fresh.requireActual(), A2dpCodecs.candidates(fresh))
            // The query may have blocked across reconnect or cancellation.
            check(current.asBoolean) { "Save request or connection is no longer current" }
            submittedAt = SystemClock.elapsedRealtime()
            readFloor[address] = submittedAt
            // A pre-write broadcast remains stale even within the same clock tick.
            broadcasts.remove(address)
            HiddenApiBypass.invoke(BluetoothA2dp::class.java, requireProxy(), "setCodecConfigPreference", device(address), config)
        }

        override fun read() = A2dpCodecs.state(status(address, submittedAt).requireActual())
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
        synchronized(automaticRestores) { automaticRestores.clear() }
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
