// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

object CodecRules {
    fun valid(request: CodecRequest, capabilities: List<CodecCapability>): Boolean =
        sane(request) && capabilities.any { it.supports(request) }

    fun sane(request: CodecRequest): Boolean =
        (request.id !is CodecId.Legacy || CodecId.legacyOrNull(request.id.type) != null) &&
            AudioParameters.isRate(request.sampleRate) &&
            (request.bitsPerSample == 0 || AudioParameters.isBitDepth(request.bitsPerSample)) &&
            (request.channelMode == 0 || AudioParameters.isChannel(request.channelMode)) &&
            (request.ldacPolicy == null || LdacQuality.supports(request.id)) &&
            (request.lhdcQuality?.let {
                LhdcCodec.canBe(request.id, it.codec) && it.codec.accepts(it.level) &&
                    (it.tag == null || it.codec.validTag(it.tag))
            } != false)

    fun matches(target: CodecRequest, actual: CodecState?): Boolean =
        actual != null && target.matchesAudio(actual.id, actual.sampleRate, actual.bitsPerSample, actual.channelMode) &&
            target.matchesProperties(actual.ldacPolicy, actual.lhdcQuality)

    fun confirmedRequest(target: CodecRequest, actual: CodecState): CodecRequest? {
        if (!matches(target, actual)) return null
        return target.copy(id = checkNotNull(actual.id), ldacPolicy = actual.ldacPolicy, lhdcQuality = actual.lhdcQuality)
    }

    // A saved profile may carry a proprietary requirement that the editor does not set.
    fun savedMatches(target: CodecRequest?, saved: CodecRequest): Boolean =
        target != null && saved.matchesAudio(target.id, target.sampleRate, target.bitsPerSample, target.channelMode) &&
            target.matchesProperties(saved.ldacPolicy, saved.lhdcQuality)

    // A saved profile may also capture a property that the submission didn't specify.
    fun includes(request: CodecRequest, required: CodecRequest): Boolean =
        required.matchesAudio(request.id, request.sampleRate, request.bitsPerSample, request.channelMode) &&
            required.matchesProperties(request.ldacPolicy, request.lhdcQuality)

    internal fun needsSave(target: CodecRequest, actual: CodecState, saved: CodecRequest, targetLhdc: LhdcCodec?): Boolean {
        val captured = confirmedRequest(target, actual)
        // The observed policy or bitrate after an audio change cannot be predicted from the current output.
        if (captured == null && target.ldacPolicy == null && target.lhdcQuality == null &&
            (LdacQuality.supports(target.id) || targetLhdc?.supportsBitrate == true)
        ) return true
        return !sameSavedTarget(captured ?: target, saved)
    }

    fun sameSavedTarget(first: CodecRequest, second: CodecRequest): Boolean =
        first.copy(id = first.id.key, lhdcQuality = first.lhdcQuality?.copy(tag = null)) ==
            second.copy(id = second.id.key, lhdcQuality = second.lhdcQuality?.copy(tag = null))

    private fun CodecRequest.matchesProperties(policy: LdacQuality?, bitrate: LhdcQuality?): Boolean =
        unmetLdacPolicy(policy) == null && unmetLhdcQuality(bitrate) == null

    private fun CodecRequest.matchesAudio(id: CodecId?, rate: Int, bits: Int, channel: Int): Boolean =
        this.id.key == id?.key && sampleRate == rate &&
            unmetBitDepth(bits) == null && unmetChannelMode(channel) == null
}

internal fun CodecRequest.unmetBitDepth(bits: Int): Int? = bitsPerSample.takeIf { it != 0 && it != bits }

internal fun CodecRequest.unmetChannelMode(channel: Int): Int? = channelMode.takeIf { it != 0 && it != channel }

internal fun CodecRequest.unmetLdacPolicy(policy: LdacQuality?): LdacQuality? = ldacPolicy?.takeUnless { it == policy }

internal fun CodecRequest.unmetLhdcQuality(quality: LhdcQuality?): LhdcQuality? =
    lhdcQuality?.takeUnless { it.matches(quality) }

// Ignore names and opaque private bits; a tag change matters for a staged LHDC write.
internal fun CodecState.sameOutput(other: CodecState): Boolean =
    id?.key == other.id?.key && sampleRate == other.sampleRate &&
        bitsPerSample == other.bitsPerSample && channelMode == other.channelMode &&
        lhdcTag == other.lhdcTag && lhdcQuality == other.lhdcQuality && ldacPolicy == other.ldacPolicy
