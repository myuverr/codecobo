// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LhdcProbe
import com.myuverr.codecobo.core.LhdcProbeGroup
import com.myuverr.codecobo.core.LhdcProbeScan
import com.myuverr.codecobo.core.LhdcProbeTarget
import com.myuverr.codecobo.core.ProbePublication
import com.myuverr.codecobo.core.readProbePosition
import com.myuverr.codecobo.platform.BluetoothRepository

internal sealed interface LhdcProbePhase {
    data object Preparing : LhdcProbePhase
    data class Scanning(val target: LhdcProbeTarget, val covered: Int, val planned: Int, val showChannel: Boolean) :
        LhdcProbePhase
    data object Finishing : LhdcProbePhase
    data object Restoring : LhdcProbePhase
}

internal enum class ProbeReportOutcome { PUBLISHED, NOT_REPLACED, CANCELLED, INCOMPLETE }
internal enum class ProbeRestoreOutcome { NO_WRITE, VERIFIED, UNVERIFIED }
internal data class LhdcProbeOutcome(val report: ProbeReportOutcome, val restore: ProbeRestoreOutcome)

/** One worker owns the scan and its restoration. Only cancellation crosses from UI to worker. */
internal class LhdcProbeRun(
    private val ownsConnection: () -> Boolean,
    private val associated: () -> Boolean,
    private val engine: ApplyEngine = ApplyEngine(),
) {
    private enum class Gate { SCANNING, CANCELLED, PUBLISHING, RESTORING }

    @Volatile private var gate = Gate.SCANNING
    private var invalid = false
    var lastSetter: Long? = null
        private set

    @Synchronized
    fun cancel(): Boolean {
        if (gate != Gate.SCANNING) return false
        gate = Gate.CANCELLED
        return true
    }

    private fun owned(): Boolean {
        if (!invalid && !ownsConnection()) invalid = true
        return !invalid
    }

    fun operationCurrent(): Boolean = owned() && gate != Gate.CANCELLED

    fun disconnected() { invalid = true }

    fun authorized(): Boolean {
        if (!owned()) return false
        val allowed = try {
            associated()
        } catch (_: SecurityException) {
            false
        }
        if (!allowed) invalid = true
        return owned()
    }

    @Synchronized
    fun admitSetter(at: Long): Boolean {
        if (!operationCurrent()) return false
        // A setter that throws after admission may already have changed the output.
        lastSetter = at
        return true
    }

    fun execute(
        device: ApplyEngine.ReadableDevice,
        readStart: () -> BluetoothRepository.Snapshot,
        publish: (LhdcProbeScan, () -> Boolean) -> ProbePublication,
        phase: (LhdcProbePhase) -> Unit,
    ): LhdcProbeOutcome {
        var origin: CodecRequest? = null
        val report = attempt(::stopped) {
            if (!operationCurrent() || !device.connected() || !authorized()) return@attempt stopped()
            val snapshot = readStart()
            if (!operationCurrent()) return@attempt stopped()
            val start = snapshot.actual
            origin = start.id?.let { id ->
                CodecRequest(id, start.sampleRate, start.bitsPerSample, start.channelMode,
                    ldacPolicy = start.ldacPolicy, lhdcQuality = start.lhdcQuality)
            }?.takeIf { !snapshot.lastKnown && AudioParameters.isBitDepth(it.bitsPerSample) &&
                AudioParameters.isChannel(it.channelMode) && CodecRules.valid(it, snapshot.capabilities) }
                ?: return@attempt ProbeReportOutcome.INCOMPLETE
            val plan = LhdcProbe.plan(snapshot.capabilities)
            if (plan.isEmpty()) return@attempt ProbeReportOutcome.INCOMPLETE
            val firstChannel = plan.first().group.channelMode
            val showChannel = plan.any { it.group.channelMode != firstChannel }
            val scan = LhdcProbe(engine).scan(device, start, plan, ::operationCurrent) { target, covered, planned ->
                phase(LhdcProbePhase.Scanning(target, covered, planned, showChannel))
            } ?: return@attempt stopped()
            if (!operationCurrent()) return@attempt stopped()
            phase(LhdcProbePhase.Finishing)
            when (publish(scan) {
                if (!operationCurrent() || !device.connected() || !authorized()) false
                else synchronized(this) {
                    if (!operationCurrent()) false else {
                        gate = Gate.PUBLISHING
                        true
                    }
                }
            }) {
                ProbePublication.PUBLISHED -> ProbeReportOutcome.PUBLISHED
                ProbePublication.SKIPPED -> if (operationCurrent()) ProbeReportOutcome.NOT_REPLACED else stopped()
                ProbePublication.NOT_CURRENT -> stopped()
            }
        }
        val restore = if (lastSetter == null) ProbeRestoreOutcome.NO_WRITE else {
            synchronized(this) { gate = Gate.RESTORING }
            phase(LhdcProbePhase.Restoring)
            attempt({ ProbeRestoreOutcome.UNVERIFIED }) {
                if (!owned() || !device.connected() || !authorized()) return@attempt ProbeRestoreOutcome.UNVERIFIED
                val target = checkNotNull(origin)
                val result = engine.apply(device, target, device.readProbePosition(), current = ::operationCurrent)
                if (result.status != ApplyEngine.Status.VERIFIED) return@attempt ProbeRestoreOutcome.UNVERIFIED

                // After an interrupted scan, matching the original output does not rule out a late scan write.
                val exhausted = report == ProbeReportOutcome.PUBLISHED || report == ProbeReportOutcome.NOT_REPLACED
                if ((exhausted || target.observedDeviation(result.stages.firstOrNull()?.before)) && owned()) {
                    ProbeRestoreOutcome.VERIFIED
                } else ProbeRestoreOutcome.UNVERIFIED
            }
        }
        return LhdcProbeOutcome(report, restore)
    }

    private fun CodecRequest.observedDeviation(state: CodecState?): Boolean = state != null &&
        (LhdcProbeGroup(id.key, sampleRate, bitsPerSample, channelMode).isKnownDifferent(state) ||
            (ldacPolicy != null && state.ldacPolicy?.let { it != ldacPolicy } == true) ||
            (lhdcQuality?.let { required -> state.lhdcQuality?.let { !required.matches(it) } } == true))

    private fun stopped(): ProbeReportOutcome {
        if (gate == Gate.CANCELLED) return ProbeReportOutcome.CANCELLED
        // Latch any loss observed before cleanup, even if access becomes available again.
        owned()
        return ProbeReportOutcome.INCOMPLETE
    }

    private inline fun <T> attempt(failed: () -> T, work: () -> T): T = try {
        work()
    } catch (_: Exception) {
        failed()
    } catch (_: LinkageError) {
        failed()
    }
}
