// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.TimeUnit.MILLISECONDS

/** Bounded progress and template evidence for an ordinary application, under the report lock. */
internal class CodecCorrection(private val target: CodecRequest, before: CodecState?) {
    private val initialCodec = before?.id?.key
    private var origin = before?.takeIf { it.id?.key == target.id.key && known(it) }
    private var reachedAt: Long? = null
    private val matchedAt = mutableMapOf<CodecField, Long>()
    private var conflict = initialCodec == target.id.key && before?.let(::unknownQuality) == true
    private var stableSince: Long? = null
    private var windowFloor: Long? = null
    private var latest: CodecState? = null
    private var latestAt: Long? = null
    private var templateRevision = 0L
    private var prepared: CodecState? = null

    class Sample internal constructor(val observed: CodecState, val revision: Long)

    fun disqualify() { conflict = true }

    fun dispatched(at: Long) {
        windowFloor = at
        stableSince = null
        prepared = null
    }

    fun observed(state: CodecState, at: Long, direct: Boolean) {
        val earlier = latest
        if (earlier?.sameCodecTemplate(state) != true) templateRevision++
        if (prepared?.sameCodecTemplate(state) == false) prepared = null
        val current = latestAt?.let { at - it >= 0 } != false && windowFloor?.let { at - it >= 0 } != false
        if (current) {
            latest = state
            latestAt = at
            if (earlier == null || target.changedFields(earlier, state).isNotEmpty()) stableSince = null
        }
        val codec = state.id?.key
        if (codec != target.id.key) {
            val reached = initialCodec == target.id.key || reachedAt?.let { at - it >= 0 } == true
            if (codec != null && (reached || initialCodec != null && codec != initialCodec)) disqualify()
            if (current) stableSince = null
            return
        }
        if (reachedAt?.let { at - it < 0 } != false) reachedAt = at
        if (!known(state)) {
            if (unknownQuality(state)) disqualify()
            if (current) stableSince = null
            return
        }
        val base = origin ?: state.also { origin = it }
        val missing = unmet(state)
        val changed = target.changedFields(base, state)
        val novel = changed.intersect(missing).let { if (target.rawRequestedQuality(state) == 0L) it - CodecField.QUALITY else it }
        if (novel.isNotEmpty() || missing.any { it !in unmet(base) || matchedAt[it]?.let { time -> at - time >= 0 } == true }) {
            disqualify()
        }
        for (field in changed - missing) {
            if (matchedAt[field]?.let { at - it < 0 } != false) matchedAt[field] = at
        }
        if (current && direct && stableSince == null) stableSince = at
    }

    fun prepare(observed: CodecState, at: Long, late: Boolean): Sample? {
        val first = stableSince ?: return null
        if (conflict || latest?.sameCodecTemplate(observed) != true || at - first < MILLISECONDS.toNanos(750)) return null
        val missing = unmet(observed)
        val advanced = matchedAt.isNotEmpty() || initialCodec != null && initialCodec != target.id.key && reachedAt != null
        if (missing.isEmpty() || !advanced && !(late && missing.size == 1)) return null
        prepared = null
        return Sample(observed, templateRevision)
    }

    // The sample may bring new inherited values, but it must not overwrite a template published while it was in flight.
    fun sampled(sample: Sample, actual: CodecState) {
        if (sample.revision == templateRevision && actual.id?.key == target.id.key && known(actual) &&
            (target.changedFields(sample.observed, actual).isEmpty() || unmet(actual).isEmpty())
        ) prepared = actual
    }

    fun admits(actual: CodecState): Boolean = !conflict && prepared?.sameCodecTemplate(actual) == true

    private fun known(state: CodecState) = target.knownAudio(state) && !unknownQuality(state)

    // The target's validated capability identifies legacy LHDC; do not resolve system names under the report lock.
    private fun unmet(state: CodecState) = target.unmet(state, target.lhdcQuality?.codec?.decode(state.specific.one))

    private fun unknownQuality(state: CodecState): Boolean {
        val raw = target.rawRequestedQuality(state) ?: return false
        return raw != 0L && if (target.ldacPolicy != null) state.ldacPolicy == null else target.lhdcQuality?.codec?.decode(raw) == null
    }
}

internal fun CodecState.sameCodecTemplate(other: CodecState): Boolean = id?.key == other.id?.key &&
    sampleRate == other.sampleRate && bitsPerSample == other.bitsPerSample && channelMode == other.channelMode &&
    specific == other.specific
