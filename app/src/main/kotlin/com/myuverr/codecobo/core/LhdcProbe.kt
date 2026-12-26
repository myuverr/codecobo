// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.CancellationException

internal data class LhdcProbeGroup(
    val id: CodecId,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val channelMode: Int,
) {
    internal fun isKnownDifferent(state: CodecState): Boolean =
        (state.id != null && state.id.key != id) ||
            (AudioParameters.isRate(state.sampleRate) && state.sampleRate != sampleRate) ||
            (AudioParameters.isBitDepth(state.bitsPerSample) && state.bitsPerSample != bitsPerSample) ||
            (AudioParameters.isChannel(state.channelMode) && state.channelMode != channelMode)
}

internal data class LhdcProbeTarget(val group: LhdcProbeGroup, val version: LhdcCodec, val level: Int) {
    fun request() = CodecRequest(group.id, group.sampleRate, group.bitsPerSample, group.channelMode,
        lhdcQuality = LhdcQuality(version, level))
}

internal enum class LhdcProbeStatus { CONFIRMED, NOT_ACHIEVED, UNCONFIRMED }

internal data class LhdcProbeEntry(val target: LhdcProbeTarget, val status: LhdcProbeStatus, val covered: Boolean)

/** An exhausted scan, not a partial snapshot of an interrupted run. */
internal data class LhdcProbeScan(
    val entries: List<LhdcProbeEntry>,
    val hasPostWriteObservation: Boolean,
    val hasWrite: Boolean,
) {
    val coveredCount = entries.count { it.covered }

    fun canPublish(hasPrevious: Boolean): Boolean =
        coveredCount > 0 && (hasPostWriteObservation ||
            (!hasWrite && entries.all { it.status == LhdcProbeStatus.CONFIRMED })) &&
            (coveredCount == entries.size || !hasPrevious)
}

internal class LhdcProbe(private val engine: ApplyEngine = ApplyEngine()) {
    /**
     * Run on one worker with a fresh starting output and plan from the same guarded connection.
     * Reads must not replay pre-write cache as current. A stopped scan returns no report.
     */
    fun scan(
        device: ApplyEngine.ReadableDevice,
        start: CodecState,
        plan: Set<LhdcProbeTarget>,
        current: () -> Boolean,
        progress: (target: LhdcProbeTarget, covered: Int, planned: Int) -> Unit = { _, _, _ -> },
    ): LhdcProbeScan? {
        val startingGroup = requireNotNull(start.probeGroup()) { "Probe requires a complete starting output" }
        val evidence = ProbeEvidence(plan)
        evidence.observe(start)
        val groups = plan.groupBy { it.group }.entries.sortedWith(
            compareBy({ it.key.id != startingGroup.id }, { it.key != startingGroup }),
        )
        fun active() = !Thread.currentThread().isInterrupted && current()

        for ((group, targets) in groups) {
            val preferred = evidence.confirmedQualities(group.id)
            val pending = ArrayDeque(targets.sortedBy { (it.version to it.level) !in preferred })
            val warmRetries = ArrayDeque<LhdcProbeTarget>()
            var triedWithoutTag = false

            while (true) {
                if (!active()) return null
                pending.removeAll(evidence::isConfirmed)
                warmRetries.removeAll(evidence::isConfirmed)
                if (pending.isEmpty() && warmRetries.isEmpty()) break
                val before = device.readProbePosition()
                if (!active()) return null
                evidence.observeBefore(before)
                val beforeGroup = before?.probeGroup()
                // Only retry a cold miss while a trusted read places us in this group.
                val warm = beforeGroup == group && warmRetries.isNotEmpty()
                val target = if (warm) warmRetries.removeFirst() else pending.removeFirstOrNull() ?: break
                if (evidence.isConfirmed(target)) continue

                val request = target.request()
                if (target.version.negotiatesTag && request.observedLhdcTag(before) == null &&
                    device.sessionLhdcTag(group.id)?.let(target.version::validTag) != true) {
                    val beforeId = before?.id?.key
                    if (beforeId == null || beforeId == group.id || triedWithoutTag) continue
                    triedWithoutTag = true
                }
                progress(target, evidence.coveredCount, plan.size)
                val result = engine.apply(device, request, before, mode = ApplyEngine.Mode.PROBE, current = ::active)
                if (!active() || result.status == ApplyEngine.Status.CANCELLED) return null
                check(!result.continuationFailed) { result.detail }
                result.stages.forEach(evidence::record)
                progress(target, evidence.coveredCount, plan.size)
                val lastFullWrite = result.stages.lastOrNull { it.submitted.lhdcQuality != null }
                if (!warm && lastFullWrite?.before?.let(group::isKnownDifferent) == true && !evidence.isConfirmed(target)) {
                    warmRetries.addLast(target)
                }
            }
        }
        return if (active()) evidence.finish() else null
    }

    companion object {
        fun plan(capabilities: List<CodecCapability>): Set<LhdcProbeTarget> = targets(capabilities).toSet()

        fun hasTargets(capabilities: List<CodecCapability>): Boolean = targets(capabilities).any()

        private fun targets(capabilities: List<CodecCapability>): Sequence<LhdcProbeTarget> = sequence {
            for (row in capabilities) {
                val version = row.lhdcBitrateCodec ?: continue
                for (rate in AudioParameters.rates(row.sampleRateMask)) {
                    for (bits in AudioParameters.bits(row.bitsPerSampleMask)) {
                        for (channel in AudioParameters.channels(row.channelModeMask)) {
                            val group = LhdcProbeGroup(row.id.key, rate, bits, channel)
                            for (level in row.lhdcLevels) {
                                val target = LhdcProbeTarget(group, version, level)
                                if (CodecRules.sane(target.request())) yield(target)
                            }
                        }
                    }
                }
            }
        }
    }
}

private class ProbeEvidence(private val plan: Set<LhdcProbeTarget>) {
    // Missing keys were not covered; a later observation can turn any attempted result into a confirmation.
    private val results = mutableMapOf<LhdcProbeTarget, LhdcProbeStatus>()
    private var hasWrite = false
    private var hasPostWriteObservation = false

    val coveredCount get() = results.size

    fun isConfirmed(target: LhdcProbeTarget) = results[target] == LhdcProbeStatus.CONFIRMED

    fun confirmedQualities(id: CodecId) = results.keys.asSequence().filter { it.group.id == id && isConfirmed(it) }
        .map { it.version to it.level }.toSet()

    fun observeBefore(state: CodecState?) {
        if (hasWrite && state != null) hasPostWriteObservation = true
        observe(state)
    }

    fun observe(state: CodecState?) {
        val group = state?.probeGroup() ?: return
        val quality = state.lhdcQuality ?: return
        val actual = LhdcProbeTarget(group, quality.codec, quality.level)
        if (actual in plan) results[actual] = LhdcProbeStatus.CONFIRMED
    }

    fun record(stage: ApplyEngine.StageEvidence) {
        observeBefore(stage.before)
        hasWrite = true
        if (stage.observations.isNotEmpty()) hasPostWriteObservation = true
        stage.observations.forEach(::observe)
        val submitted = stage.submitted
        val quality = submitted.lhdcQuality ?: return
        val group = LhdcProbeGroup(submitted.id.key, submitted.sampleRate, submitted.bitsPerSample, submitted.channelMode)
        val target = LhdcProbeTarget(group, quality.codec, quality.level)
        if (target !in plan || isConfirmed(target)) return
        results.putIfAbsent(target, LhdcProbeStatus.UNCONFIRMED)
        val deadline = stage.deadlineDirect ?: return
        if (group.isKnownDifferent(deadline) || (deadline.probeGroup() == group &&
                deadline.lhdcQuality?.let { !quality.matches(it) } == true)) {
            results[target] = LhdcProbeStatus.NOT_ACHIEVED
        }
    }

    fun finish() = LhdcProbeScan(plan.map { target ->
        val status = results[target]
        LhdcProbeEntry(target, status ?: LhdcProbeStatus.UNCONFIRMED, covered = status != null)
    }, hasPostWriteObservation, hasWrite)
}

internal fun ApplyEngine.ReadableDevice.readProbePosition(): CodecState? = try {
    read()
} catch (failure: Exception) {
    if (failure is InterruptedException || failure is CancellationException || failure is SecurityException) throw failure
    null
}

private fun CodecState.probeGroup(): LhdcProbeGroup? {
    val id = id?.key ?: return null
    if (!AudioParameters.isRate(sampleRate) || !AudioParameters.isBitDepth(bitsPerSample) ||
        !AudioParameters.isChannel(channelMode)) return null
    return LhdcProbeGroup(id, sampleRate, bitsPerSample, channelMode)
}
