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
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.followUpRequest
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import com.myuverr.codecobo.core.sameLdacOutput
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
    private var binding = false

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
                proxyBinding = ProxyBinding(service as BluetoothA2dp, proxyGeneration + 1)
                notifyChanged()
            }

            override fun onServiceDisconnected(profile: Int) {
                proxyBinding = ProxyBinding(null, proxyGeneration + 1)
                binding = false
                invalidateConnection(null)
                notifyChanged()
            }
        }, BluetoothProfile.A2DP)
        if (!requested) binding = false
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

    // current must not perform blocking reads: setter admission rechecks it under the shared lock.
    internal fun operation(
        address: String,
        authorized: (() -> Boolean)? = null,
        admitSetter: ((Long) -> Boolean)? = null,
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

            override fun write(request: CodecRequest): ApplyEngine.PendingWrite? =
                prepareAndWrite(request, null) as ApplyEngine.PendingWrite?

            private fun prepareAndWrite(
                request: CodecRequest, followUp: LdacFollowUp<BluetoothCodecStatus>?, deadline: CodecState? = null,
            ): ApplyEngine.WritePreparation? {
                check(Looper.myLooper() != Looper.getMainLooper()) { "Apply must run off the receiver thread" }
                fun DiagnosticFields.stage() {
                    if (followUp != null) {
                        code("stage", "ldac_quality"); number("previous_setter_ns", followUp.previousSetterNanos)
                    }
                }
                fun skipped(reason: String, observed: CodecState? = null): ApplyEngine.PendingWrite? {
                    diagnostic.event("codec.setter_skipped") {
                        stage(); code("reason", reason); number("generation", generation)
                        observed?.let(::actual)
                    }
                    return null
                }
                // Use only local config fields: this comparison also runs at setter admission.
                fun localOutput(status: BluetoothCodecStatus) = A2dpCodecs.state(status.requireActual(), includeSystemName = false)
                fun authorizationFailure(): String? = when {
                    authorized?.invoke() == false || !operationCurrent() -> "authorization_denied_or_stale"
                    followUp != null && !hasPermission() -> "permission_lost"
                    else -> null
                }
                if (!operationCurrent()) return skipped("operation_stale")
                diagnostic.event("codec.write_preparing") {
                    stage(); number("generation", generation)
                    if (followUp == null) target(request) else {
                        choice("target_ldac", request.ldacPolicy); actual(deadline)
                    }
                }
                val sinceSetter = synchronized(setterLock) { setterGeneration }
                val onSample: ((BluetoothCodecStatus) -> Unit)? = followUp?.let { receipt ->
                    val sampling = receipt.prepare(sinceSetter, checkNotNull(deadline)) ?: return skipped("ldac_evidence_superseded")
                    val recordSample: (BluetoothCodecStatus) -> Unit = { raw -> receipt.sampled(sampling, raw) }
                    recordSample
                }
                if (!operationCurrent()) return skipped("operation_stale")
                val binding = proxyBinding
                fun preparationCurrent(proxy: BluetoothA2dp) =
                    sinceSetter == setterGeneration && proxyBinding.service === proxy && operationCurrent()
                // No preferences, permission check, or other blocking work under the reports lock.
                fun followUpCurrent(proxy: BluetoothA2dp) = locallyCurrent() &&
                    binding.service === proxy && proxyBinding === binding && dispatchCurrent?.asBoolean == true
                val proxy: BluetoothA2dp
                val before: CodecState?
                val trustedBefore: CodecState?
                val preparedAt: Long
                val config: BluetoothCodecConfig
                val confirmedTarget: CodecRequest
                val peer: BluetoothDevice
                try {
                    proxy = requireProxy()
                    // A superseded report supplies candidates, not an output to inherit private bits from.
                    preparedAt = System.nanoTime()
                    val prepared = status(address, generation, CodecWriteReports.Age.SUPERSEDED, onWriteDisconnected, proxy, onSample)
                    if (!operationCurrent()) return skipped("operation_stale")
                    before = prepared.currentOutput?.let { A2dpCodecs.state(it.requireActual()) }
                    trustedBefore = before.takeIf { prepared.direct }
                    val candidates = A2dpCodecs.candidates(prepared.status)
                    val submitted = if (followUp == null) {
                        if (before != null) rememberTag(address, generation, before)
                        request.withLhdcTag(before)
                    } else {
                        if (trustedBefore == null) return skipped("ldac_direct_output_unavailable")
                        val quality = checkNotNull(request.ldacPolicy)
                        val exactRequest = quality.followUpRequest(checkNotNull(deadline), trustedBefore, candidates.map { it.capability })
                            ?: return skipped("ldac_output_changed_or_unsupported", trustedBefore)
                        if (CodecRules.matches(request, trustedBefore)) {
                            authorizationFailure()?.let { return skipped(it) }
                            val confirmed = synchronized(setterLock) {
                                followUp.canConfirm(setterGeneration, trustedBefore) { followUpCurrent(proxy) }
                            }
                            if (!confirmed) return skipped("ldac_evidence_superseded")
                            diagnostic.event("codec.setter_skipped") {
                                stage(); code("reason", "ldac_already_matched"); number("generation", generation)
                                choice("observed_via", ApplyEngine.ObservationSource.DIRECT_READ); actual(trustedBefore)
                            }
                            return ApplyEngine.WritePreparation.Confirmed(trustedBefore)
                        }
                        exactRequest
                    }
                    config = A2dpCodecs.preference(submitted, before, candidates)
                        ?: return skipped("no_usable_preference")
                    confirmedTarget = submitted.copy(bitsPerSample = config.bitsPerSample, channelMode = config.channelMode)
                    peer = device(address)
                } catch (failure: Exception) {
                    diagnostic.failure("codec.write_preparation_failed", failure) { stage() }
                    throw failure
                } catch (failure: LinkageError) {
                    diagnostic.failure("codec.write_preparation_failed", failure) { stage() }
                    throw failure
                }
                authorizationFailure()?.let { return skipped(it) }

                val ldacBefore = trustedBefore?.takeIf {
                    followUp == null && dispatchCurrent != null && request.ldacPolicy != null && LdacQuality.isDefault(it)
                }
                var canContinueLdac = false
                var skippedReason = "preparation_superseded"
                var invokedAt = -1L
                var returnedAt = -1L
                var setterFloor = 0L
                var setterError: Throwable? = null
                val window = try {
                    synchronized(setterLock) {
                        // No platform reads under the process-wide gate. Don't use evidence spanning another setter.
                        if (!preparationCurrent(proxy)) return@synchronized null
                        val floor = System.nanoTime()
                        val observation = reports.begin(address, generation, floor)
                        try {
                            if (!operationCurrent() || !observation.isCurrent() || admitSetter?.invoke(floor) == false) {
                                observation.close()
                                skippedReason = "setter_not_admitted"
                                return@synchronized null
                            }
                            try {
                                val nextSetter = setterGeneration + 1
                                if (followUp == null) {
                                    observation.markDispatched(nextSetter) {
                                        canContinueLdac = ldacBefore != null && reports.outputAgreesSince(address, generation, preparedAt) {
                                            ldacBefore.sameLdacOutput(localOutput(it))
                                        }
                                    }
                                } else if (!observation.markFollowUpDispatched(nextSetter,
                                    evidenceCurrent = { followUp.canDispatch(setterGeneration, checkNotNull(trustedBefore)) },
                                    runtimeCurrent = { followUpCurrent(proxy) },
                                )) {
                                    observation.close()
                                    skippedReason = "ldac_evidence_superseded"
                                    return@synchronized null
                                }
                                setterGeneration = nextSetter
                                setterFloor = floor
                                invokedAt = SystemClock.elapsedRealtime()
                                HiddenApiBypass.invoke(BluetoothA2dp::class.java, proxy, "setCodecConfigPreference", peer, config)
                                returnedAt = SystemClock.elapsedRealtime()
                            } finally {
                                setterReturned?.invoke()
                            }
                        } catch (failure: Throwable) {
                            observation.close()
                            throw failure
                        }
                        observation
                    }
                } catch (failure: Throwable) {
                    setterError = failure
                    throw failure
                } finally {
                    if (invokedAt >= 0) {
                        // The receipt is published after the gate, not between markDispatched and Binder.
                        diagnostic.event("codec.setter_called") {
                            stage(); number("setter_ns", setterFloor); number("call_elapsed_ms", invokedAt); number("generation", generation)
                            code("backend", "bluetooth_a2dp"); target(confirmedTarget); actual(before)
                        }
                        val error = setterError
                        if (returnedAt >= 0) diagnostic.event("codec.setter_returned") {
                            number("setter_ns", setterFloor); number("duration_ms", returnedAt - invokedAt)
                        } else if (error is Exception || error is LinkageError) {
                            diagnostic.failure("codec.setter_failed", error) { number("setter_ns", setterFloor) }
                        }
                    }
                } ?: return skipped(skippedReason, before.takeIf { followUp != null })
                return object : ApplyEngine.PendingWrite {
                    override val submitted = confirmedTarget
                    override val before = before
                    override val startedAtNanos = window.floor
                    override fun watchLdac(): ApplyEngine.LdacContinuation? {
                        if (!canContinueLdac) return null
                        val receipt = LdacFollowUp(checkNotNull(request.ldacPolicy), window, ::localOutput)
                        if (!receipt.start()) return null
                        return object : ApplyEngine.LdacContinuation {
                            override fun prepare(deadline: CodecState) = prepareAndWrite(request, receipt, deadline)
                            override fun close() = receipt.close()
                        }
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
