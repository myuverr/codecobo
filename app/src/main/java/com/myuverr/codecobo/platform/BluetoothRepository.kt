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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.sameOutput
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

    private data class StatusRead(
        val status: BluetoothCodecStatus,
        val currentOutput: BluetoothCodecStatus? = status,
    )
    private data class KnownTag(val generation: Long, val id: CodecId, val tag: Long)
    private data class ConnectionHint(val state: Int, val receivedAt: Long)

    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private val reports = CodecWriteReports<BluetoothCodecStatus> { a, b ->
        A2dpCodecs.state(a.requireActual()).sameOutput(A2dpCodecs.state(b.requireActual()))
    }
    private val setterLock = Any()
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
            val receivedAt = System.nanoTime()
            val generation = connectionGeneration
            val address = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)?.address
            when (intent.action) {
                CodecChanged -> if (address != null) {
                    val status = intent.getParcelableExtra(BluetoothCodecStatus.EXTRA_CODEC_STATUS, BluetoothCodecStatus::class.java)
                    if (status?.codecConfig != null) {
                        reports.report(address, generation, receivedAt, status)
                        // Capture here rather than only on request: the low-latency policy is per app, so
                        // a snapshot taken while this app is in the foreground can miss the applied
                        // parameters that another app triggered.
                        val actual = A2dpCodecs.state(status.requireActual())
                        VendorModeStore(app).recordSnapshot(address, VendorModeControl(app)
                            .stateLines(actual, A2dpCodecs.candidates(status).map { it.capability }))
                    }
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    invalidateConnection(null)
                    if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON) bind()
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> if (address != null) {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state != BluetoothProfile.STATE_CONNECTED) reports.forget(address)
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
            reports.forget(null)
            v5Tags.clear()
        } else {
            v5Tags.remove(address)
        }
        connections.incrementAndGet()
        reports.invalidate()
    }

    internal fun notifyChanged() {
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

    /** A direct observation or a broadcast usable as current output, never a display fallback. */
    @Throws(Exception::class)
    fun read(address: String): Snapshot = readSnapshot(address, CodecWriteReports.Age.CURRENT)

    internal fun readForDisplay(address: String, learnTag: () -> Boolean): Snapshot =
        readSnapshot(address, CodecWriteReports.Age.PREVIOUS_CONNECTION, learnTag)

    internal fun lastReported(address: String): Snapshot? =
        reports.cached(address, connectionGeneration)?.let { snapshot(StatusRead(it.value, currentOutput = null)) }

    private fun readSnapshot(
        address: String, maxAge: CodecWriteReports.Age, learnTag: () -> Boolean = { true },
    ): Snapshot {
        val generation = connectionGeneration
        val read = status(address, generation, maxAge)
        return snapshot(read).also {
            if (!it.lastKnown && learnTag()) rememberTag(address, generation, it.actual)
        }
    }

    private fun snapshot(read: StatusRead): Snapshot {
        val config = (read.currentOutput ?: read.status).requireActual()
        val candidates = A2dpCodecs.candidates(read.status)
        return Snapshot(A2dpCodecs.state(config), candidates.map { it.capability }, lastKnown = read.currentOutput == null)
    }

    private fun rememberTag(address: String, generation: Long, actual: CodecState) {
        val id = actual.id ?: return
        if (generation != connectionGeneration) return
        val tag = actual.v5Tag ?: return
        v5Tags[address] = KnownTag(generation, id.key, tag)
    }

    private fun directStatus(proxy: BluetoothA2dp, address: String, generation: Long): BluetoothCodecStatus = try {
        val startedAt = System.nanoTime()
        val result = HiddenApiBypass.invoke(
            BluetoothA2dp::class.java, proxy, "getCodecStatus", device(address),
        ) as BluetoothCodecStatus?
        check(result?.codecConfig != null) { "Bluetooth service has not returned codec status" }
        reports.observedDirect(address, generation, startedAt, System.nanoTime(), result)
        result
    } catch (error: LinkageError) {
        throw IllegalStateException("Platform codec query unavailable", error)
    }

    private fun status(
        address: String, generation: Long, maxAge: CodecWriteReports.Age = CodecWriteReports.Age.CURRENT,
        onDisconnected: (() -> Unit)? = null,
    ): StatusRead {
        val proxy = requireProxy()
        check(proxy.isConnected(address)) {
            onDisconnected?.invoke()
            "Device disconnected"
        }
        return try {
            StatusRead(directStatus(proxy, address, generation))
        } catch (failure: Exception) {
            val cached = reports.cached(address, generation) ?: throw failure
            if (cached.age > maxAge) throw failure
            StatusRead(cached.value, cached.currentOutput)
        }
    }

    fun operation(address: String, current: BooleanSupplier): ApplyEngine.ReadableDevice =
        operation(address, null, null, null, current)

    internal fun operation(
        address: String,
        authorized: (() -> Boolean)?,
        admitSetter: ((Long) -> Boolean)?,
        onDisconnected: (() -> Unit)?,
        current: BooleanSupplier,
    ): ApplyEngine.ReadableDevice {
        val generation = connectionGeneration
        fun operationCurrent() = !closed && generation == connectionGeneration &&
            !Thread.currentThread().isInterrupted && current.asBoolean
        return object : ApplyEngine.ReadableDevice {
            override fun connected(): Boolean {
                if (!operationCurrent()) return false
                val connected = this@BluetoothRepository.connected(address)
                if (!connected) onDisconnected?.invoke()
                return connected && operationCurrent()
            }

            override fun sessionLhdcTag(id: CodecId): Long? = v5Tags[address]
                ?.takeIf { it.generation == generation && it.id == id.key && operationCurrent() }?.tag

            override fun write(request: CodecRequest): ApplyEngine.PendingWrite? = synchronized(setterLock) {
                check(Looper.myLooper() != Looper.getMainLooper()) { "Apply must run off the receiver thread" }
                if (!operationCurrent()) return@synchronized null
                // A superseded report still supplies candidates, not an output to inherit private bits from.
                val prepared = status(address, generation, CodecWriteReports.Age.SUPERSEDED, onDisconnected)
                val before = prepared.currentOutput?.let { A2dpCodecs.state(it.requireActual()) }
                if (before != null && operationCurrent()) rememberTag(address, generation, before)
                val submitted = request.withLhdcTag(before)
                val config = A2dpCodecs.preference(submitted, before, A2dpCodecs.candidates(prepared.status))
                    ?: return@synchronized null
                val proxy = requireProxy()
                val peer = device(address)
                if (!operationCurrent() || authorized?.invoke() == false) return@synchronized null
                val floor = System.nanoTime()
                val window = reports.begin(address, generation, floor)
                try {
                    if (!operationCurrent() || !window.isCurrent() || admitSetter?.invoke(floor) == false) {
                        window.close()
                        return@synchronized null
                    }
                    window.markDispatched()
                    HiddenApiBypass.invoke(BluetoothA2dp::class.java, proxy, "setCodecConfigPreference", peer, config)
                } catch (failure: Throwable) {
                    window.close()
                    throw failure
                }
                object : ApplyEngine.PendingWrite {
                    override val submitted = submitted.copy(
                        bitsPerSample = config.bitsPerSample, channelMode = config.channelMode,
                    )
                    override val before = before
                    override val startedAtNanos = floor
                    override fun isCurrent() = window.isCurrent() && operationCurrent()
                    override fun awaitReport(timeoutNanos: Long) = window.awaitReport(timeoutNanos)
                    override fun drainReports() = window.drain().map {
                        ApplyEngine.Report(A2dpCodecs.state(it.value.requireActual()), it.receivedAt)
                    }
                    override fun close() = window.close()

                    override fun rememberBroadcastTag(actual: CodecState) {
                        if (isCurrent()) rememberTag(address, generation, actual)
                    }

                    override fun readDirect(): CodecState? {
                        if (!isCurrent()) return null
                        val state = A2dpCodecs.state(directStatus(proxy, address, generation).requireActual())
                        if (!isCurrent()) return null
                        rememberTag(address, generation, state)
                        return state
                    }
                }
            }

            override fun read(): CodecState? {
                if (!operationCurrent()) return null
                val status = status(address, generation, onDisconnected = onDisconnected)
                if (!operationCurrent()) return null
                val observed = status.currentOutput ?: return null
                return A2dpCodecs.state(observed.requireActual()).also { rememberTag(address, generation, it) }
            }
        }
    }

    /**
     * Applies the LHDC low-latency configuration the system's own switch uses — 48 kHz, 16 bit with
     * `codecSpecific1 = 0x8000` and `codecSpecific3 = 1` — or writes [restore] back. The configuration
     * in use before the write is returned so a caller can restore it later.
     */
    @Throws(Exception::class)
    fun applyLowLatency(address: String, enabled: Boolean, restore: CodecState?): CodecState? {
        val generation = connectionGeneration
        val proxy = requireProxy()
        val peer = device(address)
        val prepared = status(address, generation)
        val before = prepared.currentOutput?.let { A2dpCodecs.state(it.requireActual()) } ?: return null
        val row = A2dpCodecs.candidates(prepared.status).firstOrNull { it.capability.id.key == before.id?.key }
            ?: throw IllegalStateException("Device capabilities changed; select again after the state updates")
        val target = restore?.takeUnless { enabled } ?: before
        val specific = target.specific.let {
            if (enabled) it.copy(one = LOW_LATENCY_QUALITY, three = LOW_LATENCY_FLAG, four = it.four and LOW_LATENCY_LOSSLESS.inv())
            else it
        }
        val config = BluetoothCodecConfig.Builder().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                setExtendedCodecType(checkNotNull(row.config.extendedCodecType))
            } else {
                setCodecType(row.config.codecType)
            }
            setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
            setSampleRate(if (enabled) BluetoothCodecConfig.SAMPLE_RATE_48000 else target.sampleRate)
            setBitsPerSample(if (enabled) BluetoothCodecConfig.BITS_PER_SAMPLE_16 else target.bitsPerSample)
            setChannelMode(if (enabled) BluetoothCodecConfig.CHANNEL_MODE_STEREO else target.channelMode)
            setCodecSpecific1(specific.one)
            setCodecSpecific2(specific.two)
            setCodecSpecific3(specific.three)
            setCodecSpecific4(specific.four)
        }.build()
        HiddenApiBypass.invoke(BluetoothA2dp::class.java, proxy, "setCodecConfigPreference", peer, config)
        return before
    }

    internal fun discardReportsBefore(address: String, lastSetter: Long) = reports.discardBefore(address, lastSetter)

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
        reports.forget(null)
        reports.invalidate()
        v5Tags.clear()
        connectionStates.clear()
        val service = proxy
        proxy = null
        if (service != null) adapter?.closeProfileProxy(BluetoothProfile.A2DP, service)
    }

    private companion object {
        const val CodecChanged = "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"
        const val ActiveDeviceChanged = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"

        /** The LHDC low-latency words the system switch writes; bit 7 of codecSpecific4 is lossless. */
        const val LOW_LATENCY_QUALITY = 0x8000L
        const val LOW_LATENCY_FLAG = 1L
        const val LOW_LATENCY_LOSSLESS = 128L
    }
}
