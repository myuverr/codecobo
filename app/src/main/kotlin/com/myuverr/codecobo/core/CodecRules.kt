// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

object CodecRules {
    fun valid(request: CodecRequest, capabilities: List<CodecCapability>): Boolean =
        sane(request) && capabilities.any { it.supports(request) }

    fun sane(request: CodecRequest): Boolean =
        (request.id !is CodecId.Legacy || CodecId.legacyOrNull(request.id.type) != null) &&
            AudioParameters.isRate(request.sampleRate) &&
            request.specifiedBitDepth?.let(AudioParameters::isBitDepth) != false &&
            request.specifiedChannelMode?.let(AudioParameters::isChannel) != false &&
            (request.ldacPolicy == null || LdacQuality.supports(request.id)) &&
            (request.lhdcQuality?.let {
                LhdcCodec.canBe(request.id, it.codec) && it.codec.accepts(it.level) &&
                    (it.tag == null || it.codec.validTag(it.tag))
            } != false)

    fun matches(target: CodecRequest, actual: CodecState?): Boolean =
        actual != null && target.id.key == actual.id?.key && target.unmet(actual).isEmpty()

    fun confirmedRequest(target: CodecRequest, actual: CodecState): CodecRequest? {
        if (!matches(target, actual)) return null
        return target.copy(id = checkNotNull(actual.id), ldacPolicy = actual.ldacPolicy, lhdcQuality = actual.lhdcQuality)
    }

    // Saved audio constrains the editor, but only quality explicitly set by the editor constrains the saved profile.
    fun savedMatches(target: CodecRequest?, saved: CodecRequest): Boolean =
        target != null && saved.id.key == target.id.key && saved.sampleRate == target.sampleRate &&
            saved.unmetBitDepth(target.bitsPerSample) == null && saved.unmetChannelMode(target.channelMode) == null &&
            !target.qualityDiffers(saved.ldacPolicy, saved.lhdcQuality)

    // A saved profile may also capture a property that the submission didn't specify.
    fun includes(request: CodecRequest, required: CodecRequest): Boolean =
        required.id.key == request.id.key &&
            required.unmet(request.sampleRate, request.bitsPerSample, request.channelMode, request.ldacPolicy, request.lhdcQuality).isEmpty()

    internal fun needsSave(target: CodecRequest, actual: CodecState?, saved: CodecRequest, targetLhdc: LhdcCodec?): Boolean {
        val captured = actual?.let { confirmedRequest(target, it) }
        // The observed policy or bitrate after an audio change cannot be predicted from the current output.
        if (captured == null && target.ldacPolicy == null && target.lhdcQuality == null &&
            (LdacQuality.supports(target.id) || targetLhdc?.supportsBitrate == true)
        ) return true
        return !sameSavedTarget(captured ?: target, saved)
    }

    fun sameSavedTarget(first: CodecRequest, second: CodecRequest): Boolean =
        first.copy(id = first.id.key, lhdcQuality = first.lhdcQuality?.copy(tag = null)) ==
            second.copy(id = second.id.key, lhdcQuality = second.lhdcQuality?.copy(tag = null))

    internal sealed interface WriteChoice {
        data class Selected(val request: CodecRequest, val rowIndex: Int) : WriteChoice
        data object Unknown : WriteChoice
        data object Unsupported : WriteChoice
    }

    internal fun selectWrite(target: CodecRequest, actual: CodecState?, rows: List<CodecCapability>,
        preserveAudio: Boolean,
    ): WriteChoice {
        if (rows.isEmpty()) return WriteChoice.Unknown
        if (!sane(target)) return WriteChoice.Unsupported
        val template = actual?.takeIf { it.id?.key == target.id.key }
        val inherited = target.copy(
            bitsPerSample = target.specifiedBitDepth ?: template?.bitsPerSample ?: 0,
            channelMode = target.specifiedChannelMode ?: template?.channelMode ?: 0,
        )
        if (preserveAudio && (!AudioParameters.isBitDepth(inherited.bitsPerSample) || !AudioParameters.isChannel(inherited.channelMode)))
            return WriteChoice.Unknown
        val row = rows.indexOfFirst { it.supports(inherited) }
        if (row >= 0 && sane(inherited)) return WriteChoice.Selected(inherited, row)
        if (preserveAudio) {
            return if (rows.any { it.supports(inherited, allowUnknown = true) }) WriteChoice.Unknown
            else WriteChoice.Unsupported
        }
        val fallback = rows.indexOfFirst { it.supports(target) }
        return if (fallback >= 0) WriteChoice.Selected(target, fallback) else WriteChoice.Unsupported
    }
}

internal enum class CodecField { RATE, DEPTH, CHANNEL, QUALITY }

internal fun CodecRequest.unmet(actual: CodecState, bitrate: LhdcQuality? = actual.lhdcQuality): Set<CodecField> =
    unmet(actual.sampleRate, actual.bitsPerSample, actual.channelMode, actual.ldacPolicy, bitrate)

private fun CodecRequest.unmet(rate: Int, depth: Int, channel: Int, policy: LdacQuality?, bitrate: LhdcQuality?) = buildSet {
    if (rate != sampleRate) add(CodecField.RATE)
    if (unmetBitDepth(depth) != null) add(CodecField.DEPTH)
    if (unmetChannelMode(channel) != null) add(CodecField.CHANNEL)
    if (qualityDiffers(policy, bitrate)) add(CodecField.QUALITY)
}

private fun CodecRequest.qualityDiffers(policy: LdacQuality?, bitrate: LhdcQuality?) =
    unmetLdacPolicy(policy) != null || unmetLhdcQuality(bitrate) != null

internal fun CodecRequest.changedFields(first: CodecState, second: CodecState): Set<CodecField> = buildSet {
    if (first.sampleRate != second.sampleRate) add(CodecField.RATE)
    if (specifiedBitDepth != null && first.bitsPerSample != second.bitsPerSample) add(CodecField.DEPTH)
    if (specifiedChannelMode != null && first.channelMode != second.channelMode) add(CodecField.CHANNEL)
    if (rawRequestedQuality(first) != rawRequestedQuality(second)) add(CodecField.QUALITY)
}

internal fun CodecRequest.knownAudio(actual: CodecState): Boolean =
    AudioParameters.isRate(actual.sampleRate) &&
        (specifiedBitDepth == null || AudioParameters.isBitDepth(actual.bitsPerSample)) &&
        (specifiedChannelMode == null || AudioParameters.isChannel(actual.channelMode))

internal fun CodecRequest.rawRequestedQuality(actual: CodecState): Long? = when {
    ldacPolicy != null -> actual.specific.one
    lhdcQuality != null -> actual.specific.one and LhdcCodec.QUALITY_MASK
    else -> null
}

internal fun CodecRequest.unmetBitDepth(bits: Int?): Int? = specifiedBitDepth?.takeUnless { it == bits }

internal fun CodecRequest.unmetChannelMode(channel: Int?): Int? = specifiedChannelMode?.takeUnless { it == channel }

internal fun CodecRequest.unmetLdacPolicy(policy: LdacQuality?): LdacQuality? = ldacPolicy?.takeUnless { it == policy }

internal fun CodecRequest.unmetLhdcQuality(quality: LhdcQuality?): LhdcQuality? =
    lhdcQuality?.takeUnless { it.matches(quality) }

// Ignore names and opaque private bits; a tag change matters for a staged LHDC write.
internal fun CodecState.sameOutput(other: CodecState): Boolean =
    id?.key == other.id?.key && sampleRate == other.sampleRate &&
        bitsPerSample == other.bitsPerSample && channelMode == other.channelMode &&
        lhdcTag == other.lhdcTag && lhdcQuality == other.lhdcQuality && ldacPolicy == other.ldacPolicy
