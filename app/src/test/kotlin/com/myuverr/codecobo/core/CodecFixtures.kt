// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.platform.CodecWriteReports
import java.util.concurrent.TimeUnit.NANOSECONDS

// AOSP masks: rates 1/2 = 44.1/48 kHz; depth 1 = 16 bit; channel 2 = stereo.
internal val aac44State = CodecState(CodecId.Legacy(1), 1, 1, 2)
internal val aac48State = CodecState(CodecId.Legacy(1), 2, 1, 2)
internal val aac48Request = CodecRequest(CodecId.Legacy(1), 2, 1, 2)
internal val aacCapabilities = listOf(CodecCapability(CodecId.Legacy(1), 3, 1, 2))

internal class FakeDevice(var actual: CodecState? = aac44State) : RestoreEngine.Host, ApplyEngine.ReadableDevice {
    var isConnected = true
    var connectedForWrite = true
    var isAssociated = true
    var capabilities = aacCapabilities
    var readyDirect = true
    var beforePreparation: () -> Unit = {}
    var beforeAuthorization: () -> Unit = {}
    var afterDispatch: () -> Unit = {}
    val writes = mutableListOf<CodecRequest>()
    var lastPending: TestPendingWrite? = null
        private set
    val clock = VerificationClock()
    val reports = CodecWriteReports<CodecState>()

    override fun connected() = isConnected
    override fun associated() = isAssociated
    override fun snapshot() = RestoreEngine.Ready(actual, capabilities, direct = readyDirect)
    override fun operation(authorize: () -> Boolean, onWriteDisconnected: () -> Unit) = object : ApplyEngine.Device by this {
        override fun write(request: CodecRequest, mode: ApplyEngine.Mode) =
            prepare(request, mode == ApplyEngine.Mode.APPLICATION, authorize, onWriteDisconnected)
    }

    override fun read() = actual
    override fun write(request: CodecRequest, mode: ApplyEngine.Mode) =
        prepare(request, mode == ApplyEngine.Mode.APPLICATION, { true }, {})

    private fun prepare(
        request: CodecRequest, ordinary: Boolean, authorize: () -> Boolean, disconnected: () -> Unit,
        previous: CodecWriteReports<CodecState>.Window? = null, correction: CodecCorrection? = null,
        proof: CodecCorrection.Sample? = null, cutoff: Long? = null,
    ): ApplyEngine.WritePreparation? {
        beforePreparation()
        val direct = actual
        if (previous != null) {
            if (direct == null) return null
            reports.observedDirect("A", 1, clock.now, clock.now, direct) {
                previous.whileCurrent { checkNotNull(correction).sampled(checkNotNull(proof), it) }
            }
        }
        beforeAuthorization()
        check(connectedForWrite) {
            disconnected()
            "Device disconnected"
        }
        if (!authorize()) return null
        fun templateAdmitted() = previous == null || direct != null && checkNotNull(correction).admits(direct)
        if (ordinary && direct != null && CodecRules.matches(request, direct)) {
            return ApplyEngine.WritePreparation.Confirmed(direct).takeIf {
                previous == null || previous.whileCurrent(::templateAdmitted) == true
            }
        }
        val selected = if (previous == null) request else when (val choice = CodecRules.selectWrite(request, direct, capabilities, true)) {
            is CodecRules.WriteChoice.Selected -> choice.request
            CodecRules.WriteChoice.Unknown -> return null
            CodecRules.WriteChoice.Unsupported -> return ApplyEngine.WritePreparation.Unsupported
        }
        val progress = correction ?: if (ordinary) CodecCorrection(request, direct) else null
        val window = reports.dispatch("A", 1, { clock.now }, progress?.let { it::observed }, cutoff,
            previous = previous, onDispatch = { progress?.dispatched(it) }, admit = ::templateAdmitted,
        ) ?: return null
        return try {
            dispatch(request, selected, direct, window)
        } catch (failure: Throwable) {
            window.close()
            throw failure
        }.apply {
            if (progress != null) correctionAt = { state, at, late, expires ->
                window.whileCurrent { progress.prepare(state, at, late) }?.let {
                    prepare(request, true, authorize, disconnected, window, progress, it, expires)
                }
            }
        }
    }

    private fun dispatch(
        request: CodecRequest, submitted: CodecRequest, before: CodecState?, observation: CodecWriteReports<CodecState>.Window,
    ): TestPendingWrite {
        writes += request
        afterDispatch()
        return TestPendingWrite(submitted, before, clock, observation) {
            read()?.also {
                val sampleTime = maxOf(clock.now, observation.floor + 1)
                reports.observedDirect("A", 1, sampleTime, sampleTime, it)
            }
        }.apply {
            publish = { at, state -> reports.report("A", 1, at, state) }
            lastPending = this
        }
    }
}

internal class VerificationClock {
    var now = 1L
    var afterWait: () -> Unit = {}
    val engine = ApplyEngine { now }
    fun millisSince(start: Long) = NANOSECONDS.toMillis(now - start)
}

internal class TestPendingWrite(
    override val submitted: CodecRequest,
    override val before: CodecState?,
    private val clock: VerificationClock,
    private val window: CodecWriteReports<CodecState>.Window? = null,
    private val direct: () -> CodecState?,
) : ApplyEngine.PendingWrite {
    override val startedAtNanos = window?.floor ?: clock.now
    var publish: ((Long, CodecState) -> Unit)? = null
    var correctionAt: (CodecState, Long, Boolean, Long) -> ApplyEngine.WritePreparation? = { _, _, _, _ -> null }
    override fun correct(actual: CodecState, at: Long, late: Boolean, cutoff: Long) = correctionAt(actual, at, late, cutoff)
    val reads = mutableListOf<Long>()
    var verification: ApplyEngine.Verification? = null
        private set
    val outputObservations = mutableListOf<Pair<CodecState, ApplyEngine.ObservationSource>>()
    private val reports = mutableListOf<ApplyEngine.Report>()
    private var closed = false

    fun report(actual: CodecState) {
        val at = clock.now.coerceAtLeast(startedAtNanos + 1)
        publish?.invoke(at, actual) ?: reports.add(ApplyEngine.Report(actual, at))
    }

    override fun isCurrent() = !closed && (window?.isCurrent() != false)
    override fun readDirect(): CodecState? {
        reads += clock.millisSince(startedAtNanos)
        return direct()
    }

    override fun drainReports() = window?.drain()?.map { ApplyEngine.Report(it.value, it.receivedAt) }
        ?: reports.toList().also { reports.clear() }

    private fun hasReports() = window?.awaitReport(0) ?: reports.isNotEmpty()

    override fun awaitReport(timeoutNanos: Long): Boolean {
        if (!hasReports()) {
            clock.now += timeoutNanos
            clock.afterWait()
        }
        return hasReports()
    }

    override fun outputObserved(actual: CodecState, source: ApplyEngine.ObservationSource, index: Int) {
        outputObservations += actual to source
    }

    override fun verificationFinished(evidence: ApplyEngine.Verification) { verification = evidence }

    override fun close() {
        closed = true
        window?.close()
    }
}
