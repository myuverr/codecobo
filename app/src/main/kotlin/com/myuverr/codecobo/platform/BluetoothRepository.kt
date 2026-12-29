// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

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
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.CodecCorrection
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import com.myuverr.codecobo.core.sameCodecTemplate
import com.myuverr.codecobo.core.sameOutput
import com.myuverr.codecobo.core.v5Tag
import com.myuverr.codecobo.core.withLhdcTag
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier
import org.lsposed.hiddenapibypass.HiddenApiBypass

@SuppressLint("MissingPermission")
class BluetoothRepository(context: Context, private val changed: Runnable) : AutoCloseable {
    data class DeviceInfo(val address: String, val name: String, val active: Boolean, val hasName: Boolean = true) {
        val knownName: String? get() = name.takeIf { hasName }
    }

    class Snapshot internal constructor(
        val actual: CodecState,
        val capabilities: List<CodecCapability>,
        /** True when this is a previously reported state rather than a current observation. */
        val lastKnown: Boolean = false,
        internal val direct: Boolean = false,
    )

    private data class StatusRead(
        val status: BluetoothCodecStatus,
        val currentOutput: BluetoothCodecStatus? = status,
        val direct: Boolean = false,
    )
    private data class KnownTag(val generation: Long, val id: CodecId, val tag: Long)
    private data class ConnectionHint(val state: A2dpState?, val receivedAt: Long)

    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private val reports = CodecWriteReports<BluetoothCodecStatus> { a, b ->
        A2dpCodecs.state(a.requireActual()).sameOutput(A2dpCodecs.state(b.requireActual()))
    }
    private val v5Tags = ConcurrentHashMap<String, KnownTag>()
    private val connectionStates = ConcurrentHashMap<String, ConnectionHint>()
    private val connections = AtomicLong()
    private val activity = AtomicLong()
    val connectionGeneration: Long get() = connections.get()
    // Activity changes invalidate observations, not connection-bound save transactions.
    val activityGeneration: Long get() = activity.get()
    private data class ProxyBinding(val service: BluetoothA2dp?, val generation: Long)
    @Volatile private var proxyBinding = ProxyBinding(null, 0L)
    internal val proxyGeneration get() = proxyBinding.generation
    private val proxy get() = proxyBinding.service

    private var activityAddress: String? = null
    private var activityReported = false
    @Volatile private var closed = false
    @Volatile private var binding = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val receivedAt = System.nanoTime()
            val generation = connectionGeneration
            val address = intent.bluetoothDevice?.address
            when (intent.action) {
                CodecChanged -> if (address != null) {
                    val status = intent.getParcelableExtra(BluetoothCodecStatus.EXTRA_CODEC_STATUS, BluetoothCodecStatus::class.java)
                    if (status?.codecConfig != null) reports.report(address, generation, receivedAt, status)
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    invalidateConnection(null)
                    if (AdapterState.from(intent.adapterStateCode) == AdapterState.ON) bind()
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> if (address != null) {
                    val state = A2dpState.from(intent.a2dpStateCode)
                    if (state != A2dpState.CONNECTED) reports.forget(address)
                    connectionStates[address] = ConnectionHint(state, SystemClock.elapsedRealtime())
                    invalidateConnection(address)
                }
                ActiveDeviceChanged -> if (!activityReported || activityAddress != address) {
                    activityReported = true
                    activityAddress = address
                    activity.incrementAndGet()
                }
            }
            if (intent.action != CodecChanged) AbsoluteVolumeControl.observeBluetooth(intent)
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
            (hint.state == A2dpState.DISCONNECTED || hint.state == A2dpState.DISCONNECTING)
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

    fun hasPermission(): Boolean = BackgroundStatus.hasNearbyPermission(app)

    fun enabled(): Boolean = hasPermission() && adapter?.isEnabled == true

    internal val hasAdapter get() = adapter != null
    internal fun adapterState(): AdapterState? = adapter?.state?.let(AdapterState::from)
    internal val awaitingA2dpProxy get() = binding && proxy == null

    fun bind() {
        val adapter = adapter ?: return
        if (closed || binding || proxy != null || !enabled()) return
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
                if (closed) {
                    adapter.closeProfileProxy(profile, service)
                    return
                }
                proxyBinding = ProxyBinding(service as BluetoothA2dp, proxyGeneration + 1)
                binding = false
                notifyChanged()
            }

            override fun onServiceDisconnected(profile: Int) {
                proxyBinding = ProxyBinding(null, proxyGeneration + 1)
                binding = false
                invalidateConnection(null)
                notifyChanged()
            }
        }
        binding = true
        var requested = false
        try {
            requested = adapter.getProfileProxy(app, listener, BluetoothProfile.A2DP)
        } finally {
            if (!requested) binding = false
        }
    }

    fun devices(): List<DeviceInfo> {
        val proxy = requireProxy()
        val active = activeAddress(proxy)
        return proxy.connectedDevices.map { device ->
            val name = device.name?.takeUnless(String::isBlank)
            DeviceInfo(device.address, name ?: app.getString(R.string.notification_unnamed_device),
                device.address == active, hasName = name != null)
        }
    }

    internal data class VolumeConnections(val addresses: Set<String>, val generation: Long)

    internal fun volumeConnections(): VolumeConnections? {
        val binding = proxyBinding
        val a2dp = binding.service ?: return null
        if (closed || !enabled()) return null
        val connected = a2dp.connectedDevices.mapNotNull { device ->
            normalizeBluetoothAddress(device.address)?.takeUnless(::disconnectedHint)
        }.toSet()
        return VolumeConnections(connected, binding.generation).takeIf(::volumeConnectionsCurrent)
    }

    // The generation is published with the binding, before any queued notification.
    internal fun volumeConnectionsCurrent(sample: VolumeConnections): Boolean =
        proxyBinding.let { it.service != null && it.generation == sample.generation }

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
        return Snapshot(A2dpCodecs.state(config), candidates.map { it.capability },
            lastKnown = read.currentOutput == null, direct = read.direct)
    }

    private fun rememberTag(address: String, generation: Long, actual: CodecState) {
        val id = actual.id ?: return
        if (generation != connectionGeneration) return
        val tag = actual.v5Tag ?: return
        v5Tags[address] = KnownTag(generation, id.key, tag)
    }

    private fun directStatus(
        proxy: BluetoothA2dp, address: String, generation: Long, onSample: ((BluetoothCodecStatus) -> Unit)? = null,
    ): BluetoothCodecStatus = try {
        val startedAt = System.nanoTime()
        val result = HiddenApiBypass.invoke(
            BluetoothA2dp::class.java, proxy, "getCodecStatus", device(address),
        ) as BluetoothCodecStatus?
        check(result?.codecConfig != null) { "Bluetooth service has not returned codec status" }
        reports.observedDirect(address, generation, startedAt, System.nanoTime(), result, onSample)
        result
    } catch (error: LinkageError) {
        throw IllegalStateException("Platform codec query unavailable", error)
    }

    private fun status(
        address: String, generation: Long, maxAge: CodecWriteReports.Age = CodecWriteReports.Age.CURRENT,
        onDisconnected: (() -> Unit)? = null,
        proxy: BluetoothA2dp = requireProxy(),
        onSample: ((BluetoothCodecStatus) -> Unit)? = null,
    ): StatusRead {
        check(proxy.isConnected(address)) {
            onDisconnected?.invoke()
            "Device disconnected"
        }
        return try {
            StatusRead(directStatus(proxy, address, generation, onSample), direct = true)
        } catch (failure: Exception) {
            val cached = reports.cached(address, generation) ?: throw failure
            if (cached.age > maxAge) throw failure
            StatusRead(cached.value, cached.currentOutput)
        }
    }

    private data class CorrectionAttempt(
        val previous: CodecWriteReports<BluetoothCodecStatus>.Window,
        val evidence: CodecCorrection,
        val sample: CodecCorrection.Sample,
        val cutoff: Long,
    )

    // When no separate dispatchCurrent is supplied, current must be safe to recheck under setter admission.
    internal fun operation(
        address: String,
        authorized: (() -> Boolean)? = null,
        admitSetter: (() -> Boolean)? = null,
        setterDispatched: ((Long) -> Unit)? = null,
        onDisconnected: (() -> Unit)? = null,
        onWriteDisconnected: (() -> Unit)? = onDisconnected,
        setterReturned: (() -> Unit)? = null,
        diagnostic: DiagnosticOperation,
        dispatchCurrent: BooleanSupplier? = null,
        current: BooleanSupplier,
    ): ApplyEngine.ReadableDevice {
        val generation = connectionGeneration
        fun locallyCurrent() = !closed && generation == connectionGeneration && !Thread.currentThread().isInterrupted
        fun operationCurrent() = locallyCurrent() && current.asBoolean
        return object : ApplyEngine.ReadableDevice {
            override fun connected(): Boolean {
                if (!operationCurrent()) return false
                val connected = this@BluetoothRepository.connected(address)
                if (!connected) onDisconnected?.invoke()
                return connected && operationCurrent()
            }

            override fun sessionLhdcTag(id: CodecId): Long? = v5Tags[address]
                ?.takeIf { it.generation == generation && it.id == id.key && operationCurrent() }?.tag

            override fun write(request: CodecRequest, mode: ApplyEngine.Mode): ApplyEngine.WritePreparation? =
                prepareAndWrite(request, mode)

            private fun prepareAndWrite(
                request: CodecRequest, mode: ApplyEngine.Mode, correction: CorrectionAttempt? = null,
            ): ApplyEngine.WritePreparation? {
                check(Looper.myLooper() != Looper.getMainLooper()) { "Apply must run off the receiver thread" }
                fun skipped(reason: String, observed: CodecState? = null): ApplyEngine.PendingWrite? {
                    diagnostic.event("codec.setter_skipped") {
                        code("reason", reason); number("generation", generation); observed?.let(::actual)
                    }
                    return null
                }
                fun localOutput(status: BluetoothCodecStatus) =
                    A2dpCodecs.state(status.requireActual(), includeSystemName = false)
                fun authorizationFailure(): String? = when {
                    authorized?.invoke() == false || !operationCurrent() -> "authorization_denied_or_stale"
                    !hasPermission() -> "permission_lost"
                    else -> null
                }
                if (!operationCurrent() || correction?.let { System.nanoTime() - it.cutoff >= 0 } == true)
                    return skipped("operation_stale")
                diagnostic.event("codec.write_preparing") { number("generation", generation); target(request) }
                if (correction?.previous?.isCurrent() == false) return skipped("preparation_superseded")
                val sinceSetter = synchronized(setterLock) { setterGeneration }
                val binding = proxyBinding
                fun eligible() = locallyCurrent() && proxyBinding === binding && setterGeneration == sinceSetter &&
                    (dispatchCurrent?.asBoolean ?: current.asBoolean)
                val proxy: BluetoothA2dp
                val before: CodecState?
                val trusted: CodecState?
                val preparedAt: Long
                fun agreesWithRecentOutput(actual: CodecState, preparedAt: Long, admit: () -> Boolean = { true }) =
                    reports.recentOutputAgrees(address, generation, preparedAt, admit) { actual.sameCodecTemplate(localOutput(it)) }
                fun admitsCorrection(actual: CodecState?) =
                    correction == null || actual != null && correction.evidence.admits(actual)
                fun preparedOutputCurrent(actual: CodecState, preparedAt: Long) = synchronized(setterLock) {
                    if (correction == null) agreesWithRecentOutput(actual, preparedAt, ::eligible)
                    else correction.previous.whileCurrent { admitsCorrection(actual) && eligible() } == true
                }
                val config: BluetoothCodecConfig
                val submitted: CodecRequest
                val peer: BluetoothDevice
                try {
                    proxy = requireProxy()
                    preparedAt = System.nanoTime()
                    val sampled: ((BluetoothCodecStatus) -> Unit)? = correction?.let { attempt ->
                        { output -> attempt.previous.whileCurrent { attempt.evidence.sampled(attempt.sample, localOutput(output)) } }
                    }
                    // A superseded report supplies candidates, not a private template or proof of current output.
                    val prepared = status(address, generation, CodecWriteReports.Age.SUPERSEDED, onWriteDisconnected, proxy, sampled)
                    if (!operationCurrent()) return skipped("operation_stale")
                    before = prepared.currentOutput?.let { A2dpCodecs.state(it.requireActual()) }
                    trusted = before.takeIf { prepared.direct }
                    if (mode == ApplyEngine.Mode.APPLICATION && CodecRules.matches(request, trusted)) {
                        val matched = checkNotNull(trusted)
                        authorizationFailure()?.let { return skipped(it) }
                        if (!preparedOutputCurrent(matched, preparedAt)) return skipped("preparation_superseded")
                        diagnostic.event("codec.setter_skipped") {
                            code("reason", "already_matched"); number("generation", generation)
                            choice("observed_via", ApplyEngine.ObservationSource.DIRECT_READ); actual(matched)
                        }
                        return ApplyEngine.WritePreparation.Confirmed(matched)
                    }
                    if (correction != null) {
                        if (trusted == null) return skipped("direct_output_unavailable")
                        if (correction.previous.whileCurrent { admitsCorrection(trusted) } != true)
                            return skipped("preparation_superseded")
                    }
                    if (before != null) rememberTag(address, generation, before)
                    val target = request.withLhdcTag(before)
                    val candidates = A2dpCodecs.candidates(prepared.status)
                    val choice = CodecRules.selectWrite(target, before, candidates.map { it.capability }, preserveAudio = correction != null)
                    when (choice) {
                        CodecRules.WriteChoice.Unknown -> return skipped("no_usable_preference")
                        CodecRules.WriteChoice.Unsupported -> {
                            require(correction != null) { "Device capabilities changed; select again after the state updates" }
                            skipped("no_usable_preference")
                            return ApplyEngine.WritePreparation.Unsupported.takeIf {
                                trusted != null && preparedOutputCurrent(trusted, preparedAt)
                            }
                        }
                        is CodecRules.WriteChoice.Selected -> {
                            submitted = choice.request
                            config = A2dpCodecs.preference(submitted, before, candidates[choice.rowIndex])
                                ?: return skipped("no_usable_preference")
                        }
                    }
                    peer = device(address)
                } catch (failure: Exception) {
                    diagnostic.failure("codec.write_preparation_failed", failure)
                    throw failure
                } catch (failure: LinkageError) {
                    diagnostic.failure("codec.write_preparation_failed", failure)
                    throw failure
                }
                authorizationFailure()?.let { return skipped(it) }

                val evidence = correction?.evidence ?: if (mode == ApplyEngine.Mode.APPLICATION) CodecCorrection(request, trusted) else null
                val observe: ((BluetoothCodecStatus, Long, Boolean) -> Unit)? = evidence?.let { progress ->
                    { raw, at, direct -> progress.observed(localOutput(raw), at, direct) }
                }
                var invokedAt = -1L
                var returnedAt = -1L
                var setterFloor = 0L
                var setterError: Throwable? = null
                val window = try {
                    synchronized(setterLock) {
                        if (!eligible() || admitSetter?.invoke() == false) return@synchronized null
                        try {
                            // Final admission runs after waiting for both locks. No permission, Room or Binder reads here.
                            val observation = reports.dispatch(address, generation, System::nanoTime, observe,
                                cutoff = correction?.cutoff, previous = correction?.previous, onDispatch = { evidence?.dispatched(it) },
                            ) {
                                if (evidence != null && correction == null && trusted != null &&
                                    !agreesWithRecentOutput(trusted, preparedAt)
                                ) evidence.disqualify()
                                admitsCorrection(trusted) && eligible()
                            } ?: return@synchronized null
                            try {
                                setterGeneration++
                                setterFloor = observation.floor
                                invokedAt = SystemClock.elapsedRealtime()
                                setterDispatched?.invoke(setterFloor)
                                HiddenApiBypass.invoke(BluetoothA2dp::class.java, proxy, "setCodecConfigPreference", peer, config)
                                returnedAt = SystemClock.elapsedRealtime()
                            } catch (failure: Throwable) {
                                observation.close()
                                throw failure
                            }
                            observation
                        } finally {
                            setterReturned?.invoke()
                        }
                    }
                } catch (failure: Throwable) {
                    setterError = failure
                    throw failure
                } finally {
                    if (invokedAt >= 0) {
                        diagnostic.event("codec.setter_called") {
                            number("setter_ns", setterFloor); number("call_elapsed_ms", invokedAt); number("generation", generation)
                            code("backend", "bluetooth_a2dp"); target(submitted); actual(before)
                        }
                        val error = setterError
                        if (returnedAt >= 0) diagnostic.event("codec.setter_returned") {
                            number("setter_ns", setterFloor); number("duration_ms", returnedAt - invokedAt)
                        } else if (error is Exception || error is LinkageError) {
                            diagnostic.failure("codec.setter_failed", error) { number("setter_ns", setterFloor) }
                        }
                    }
                } ?: return skipped("setter_not_admitted", before.takeIf { correction != null })
                return object : ApplyEngine.PendingWrite {
                    override val submitted = submitted
                    override val before = before
                    override val startedAtNanos = window.floor

                    override fun correct(actual: CodecState, at: Long, late: Boolean, cutoff: Long): ApplyEngine.WritePreparation? {
                        val progress = evidence ?: return null
                        val proof = window.whileCurrent { progress.prepare(actual, at, late) } ?: return null
                        return prepareAndWrite(request, ApplyEngine.Mode.APPLICATION, CorrectionAttempt(window, progress, proof, cutoff))
                    }

                    override fun isCurrent() = window.isCurrent() && operationCurrent()
                    override fun awaitReport(timeoutNanos: Long) = window.awaitReport(timeoutNanos)
                    override fun drainReports() = window.drain().map {
                        ApplyEngine.Report(A2dpCodecs.state(it.value.requireActual()), it.receivedAt)
                    }
                    override fun close() = window.close()

                    override fun outputObserved(actual: CodecState, source: ApplyEngine.ObservationSource, index: Int) {
                        diagnostic.event("codec.readback_observed") {
                            number("setter_ns", startedAtNanos); number("observation", index)
                            choice("observed_via", source); actual(actual)
                        }
                    }

                    override fun verificationFinished(evidence: ApplyEngine.Verification) {
                        diagnostic.event("codec.verification_finished") {
                            number("setter_ns", startedAtNanos)
                            verification(evidence)
                        }
                    }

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
        val service = proxy
        proxyBinding = ProxyBinding(null, proxyGeneration + 1)
        app.unregisterReceiver(receiver)
        reports.forget(null)
        reports.invalidate()
        v5Tags.clear()
        connectionStates.clear()
        if (service != null) adapter?.closeProfileProxy(BluetoothProfile.A2DP, service)
    }

    companion object {
        // A system setter can still be in flight after the last owner closes a repository.
        private val setterLock = Any()
        private var setterGeneration = 0L
        private const val CodecChanged = "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"
        internal const val ActiveDeviceChanged = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"
    }
}
