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
            (request.ldacQuality == null || LdacQuality.supports(request.id))

    fun matches(target: CodecRequest, actual: CodecState?): Boolean =
        actual != null && target.matchesAudio(actual.id, actual.sampleRate, actual.bitsPerSample, actual.channelMode) &&
            target.ldacQuality?.matches(actual) != false

    /** Retain the requested fields and capture a known quality only after matching final readback. */
    fun confirmedRequest(target: CodecRequest, actual: CodecState): CodecRequest? {
        if (!matches(target, actual)) return null
        return target.copy(id = checkNotNull(actual.id), ldacQuality = target.ldacQuality ?: LdacQuality.observe(actual))
    }

    // The editor need not own a quality requirement for a saved profile to match it.
    fun savedMatches(target: CodecRequest?, saved: CodecRequest): Boolean =
        target != null && saved.matchesAudio(target.id, target.sampleRate, target.bitsPerSample, target.channelMode) &&
            (target.ldacQuality == null || target.ldacQuality == saved.ldacQuality)

    // A saved profile may also capture a quality that the submission didn't specify.
    fun includes(request: CodecRequest, required: CodecRequest): Boolean =
        required.matchesAudio(request.id, request.sampleRate, request.bitsPerSample, request.channelMode) &&
            (required.ldacQuality == null || required.ldacQuality == request.ldacQuality)

    fun needsSave(target: CodecRequest, actual: CodecState, saved: CodecRequest): Boolean {
        val captured = confirmedRequest(target, actual)
        // An implicit LDAC policy after applying audio cannot be predicted from the current output.
        if (captured == null && target.ldacQuality == null && LdacQuality.supports(target.id)) return true
        return !sameSavedTarget(captured ?: target, saved)
    }

    fun sameSavedTarget(first: CodecRequest, second: CodecRequest): Boolean = when {
        first.id == second.id -> first == second
        first.id.key == second.id.key -> first.copy(id = second.id) == second
        else -> false
    }

    private fun CodecRequest.matchesAudio(id: CodecId?, rate: Int, bits: Int, channel: Int): Boolean =
        this.id.key == id?.key && sampleRate == rate &&
            (bitsPerSample == 0 || bitsPerSample == bits) && (channelMode == 0 || channelMode == channel)
}
