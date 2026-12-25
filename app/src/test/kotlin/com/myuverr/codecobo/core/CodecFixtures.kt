// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.platform.CodecWriteReports
import com.myuverr.codecobo.platform.LdacFollowUp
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
    var prepareDirect = true
    var beforePreparation: () -> Unit = {}
    var beforeAuthorization: () -> Unit = {}
    var admitSetter: () -> Boolean = { true }
    var setterReturned: () -> Unit = {}
    var afterDispatch: () -> Unit = {}
    val writes = mutableListOf<CodecRequest>()
    var lastPending: TestPendingWrite? = null
        private set
    val clock = VerificationClock()
    val reports = CodecWriteReports<CodecState>()
    var setterSequence = 0L

    override fun connected() = isConnected
    override fun associated() = isAssociated
    override fun snapshot() = RestoreEngine.Ready(actual, capabilities, direct = readyDirect)
    override fun operation(authorize: () -> Boolean, onWriteDisconnected: () -> Unit) = object : ApplyEngine.Device by this {
        override fun write(request: CodecRequest) = prepare(request) as ApplyEngine.PendingWrite?

        private fun prepare(
            request: CodecRequest, followUp: LdacFollowUp<CodecState>? = null, deadline: CodecState? = null,
        ): ApplyEngine.WritePreparation? {
            val sinceSetter = setterSequence
            val sampling = followUp?.let { it.prepare(sinceSetter, checkNotNull(deadline)) ?: return null }
            beforePreparation()
            val before = actual
            val directBefore = before.takeIf { prepareDirect }
            val submitted = if (followUp != null) {
                if (directBefore == null) return null
                reports.observedDirect("A", 1, clock.now, clock.now, directBefore) { followUp.sampled(checkNotNull(sampling), it) }
                checkNotNull(request.ldacPolicy).followUpRequest(checkNotNull(deadline), directBefore, capabilities) ?: return null
            } else request
            beforeAuthorization()
            check(connectedForWrite) {
                onWriteDisconnected()
                "Device disconnected"
            }
            if (!authorize() || sinceSetter != setterSequence) return null
            if (followUp != null && CodecRules.matches(request, directBefore)) {
                val confirmed = checkNotNull(directBefore)
                return if (followUp.canConfirm(setterSequence, confirmed) { sinceSetter == setterSequence }) {
                    ApplyEngine.WritePreparation.Confirmed(confirmed)
                } else null
            }
            if (!admitSetter()) return null
            return try {
                val observation = reports.begin("A", 1, clock.now)
                val nextSetter = setterSequence + 1
                if (followUp == null) {
                    observation.markDispatched(nextSetter)
                } else if (!observation.markFollowUpDispatched(nextSetter,
                    evidenceCurrent = { followUp.canDispatch(setterSequence, checkNotNull(directBefore)) },
                    runtimeCurrent = { sinceSetter == setterSequence },
                )) {
                    observation.close()
                    return null
                }
                setterSequence = nextSetter
                val watch: (() -> ApplyEngine.LdacContinuation?)? =
                    if (followUp == null && request.ldacPolicy != null && directBefore != null && LdacQuality.isDefault(directBefore)) {
                        {
                            val receipt = LdacFollowUp(request.ldacPolicy, observation) { it }
                            if (!receipt.start()) null else object : ApplyEngine.LdacContinuation {
                                override fun prepare(deadline: CodecState) = prepare(request, receipt, deadline)
                                override fun close() = receipt.close()
                            }
                        }
                    } else null
                dispatch(submitted, before, watch, observation)
            } finally {
                setterReturned()
            }
        }
    }
    override fun read() = actual
    override fun write(request: CodecRequest): ApplyEngine.PendingWrite = dispatch(request, actual)

    private fun dispatch(
        request: CodecRequest, before: CodecState?, watch: (() -> ApplyEngine.LdacContinuation?)? = null,
        observation: CodecWriteReports<CodecState>.Window? = null,
    ): ApplyEngine.PendingWrite {
        writes += request
        afterDispatch()
        return TestPendingWrite(request, before, clock) {
            read()?.also { if (observation != null) reports.observedDirect("A", 1, clock.now, clock.now, it) }
        }.apply {
            startLdacWatch = watch
            onClose = { observation?.close() }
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
    private val direct: () -> CodecState?,
) : ApplyEngine.PendingWrite {
    override val startedAtNanos = clock.now
    var startLdacWatch: (() -> ApplyEngine.LdacContinuation?)? = null
    override fun watchLdac() = startLdacWatch?.invoke()
    var onClose: () -> Unit = {}
    val reads = mutableListOf<Long>()
    var verification: ApplyEngine.Verification? = null
        private set
    val outputObservations = mutableListOf<Pair<CodecState, ApplyEngine.ObservationSource>>()
    private val reports = mutableListOf<ApplyEngine.Report>()
    private var closed = false

    fun report(actual: CodecState) {
        reports += ApplyEngine.Report(actual, clock.now.coerceAtLeast(startedAtNanos + 1))
    }

    override fun isCurrent() = !closed
    override fun readDirect(): CodecState? {
        reads += clock.millisSince(startedAtNanos)
        return direct()
    }

    override fun drainReports() = reports.toList().also { reports.clear() }

    override fun awaitReport(timeoutNanos: Long): Boolean {
        if (reports.isEmpty()) {
            clock.now += timeoutNanos
            clock.afterWait()
        }
        return reports.isNotEmpty()
    }

    override fun outputObserved(actual: CodecState, source: ApplyEngine.ObservationSource, index: Int) {
        outputObservations += actual to source
    }

    override fun verificationFinished(evidence: ApplyEngine.Verification) { verification = evidence }

    override fun close() {
        closed = true
        onClose()
    }
}
