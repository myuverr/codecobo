// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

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
    var beforeAuthorization: () -> Unit = {}
    var afterDispatch: () -> Unit = {}
    val writes = mutableListOf<CodecRequest>()
    var lastPending: TestPendingWrite? = null
        private set
    val clock = VerificationClock()

    override fun connected() = isConnected
    override fun associated() = isAssociated
    override fun snapshot() = RestoreEngine.Ready(actual, capabilities)
    override fun operation(authorize: () -> Boolean, onWriteDisconnected: () -> Unit) = object : ApplyEngine.Device by this {
        override fun write(request: CodecRequest): ApplyEngine.PendingWrite? {
            beforeAuthorization()
            check(connectedForWrite) {
                onWriteDisconnected()
                "Device disconnected"
            }
            return if (authorize()) this@FakeDevice.write(request) else null
        }
    }
    override fun read() = actual
    override fun write(request: CodecRequest): ApplyEngine.PendingWrite {
        writes += request
        afterDispatch()
        return TestPendingWrite(request, actual, clock, ::read).also { lastPending = it }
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
    }
}
