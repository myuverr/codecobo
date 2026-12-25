// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.bluetooth.BluetoothCodecConfig

enum class LdacQuality(val code: Long) {
    QUALITY(1000),
    BALANCED(1001),
    CONNECTION(1002),
    ADAPTIVE(1003);

    fun applyTo(base: CodecSpecific): CodecSpecific = base.copy(one = code)

    companion object {
        @Suppress("DEPRECATION") // API 33–34 identify LDAC by the platform's legacy type.
        fun supports(id: CodecId?): Boolean =
            id?.key == CodecId.SONY_LDAC || id == CodecId.Legacy(BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)

        fun decode(code: Long): LdacQuality? = entries.firstOrNull { it.code == code }

        fun observe(actual: CodecState): LdacQuality? =
            actual.takeIf { supports(it.id) }?.specific?.one?.let(::decode)

        fun isDefault(actual: CodecState): Boolean = supports(actual.id) && actual.specific.one == 0L
    }
}

internal fun CodecState.sameLdacAudio(other: CodecState): Boolean =
    id?.key == other.id?.key && sampleRate == other.sampleRate &&
        bitsPerSample == other.bitsPerSample && channelMode == other.channelMode

// The normal output equivalence cannot distinguish default from an unrecognized nonzero policy.
internal fun CodecState.sameLdacOutput(other: CodecState): Boolean =
    sameLdacAudio(other) && specific.one == other.specific.one

internal fun LdacQuality.followUpRequest(
    deadline: CodecState, before: CodecState, capabilities: List<CodecCapability>,
): CodecRequest? {
    val id = before.id ?: return null
    if (!before.sameLdacAudio(deadline) || (before.specific.one != 0L && before.specific.one != code) ||
        !AudioParameters.isBitDepth(before.bitsPerSample) || !AudioParameters.isChannel(before.channelMode)
    ) return null
    val request = CodecRequest(id, before.sampleRate, before.bitsPerSample, before.channelMode, ldacPolicy = this)
    return request.takeIf { CodecRules.valid(it, capabilities) }
}
