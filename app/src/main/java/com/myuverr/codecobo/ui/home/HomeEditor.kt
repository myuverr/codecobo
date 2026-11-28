// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import java.io.Serializable

internal val CodecCapability.rates get() = AudioParameters.rates(sampleRateMask)
internal val CodecCapability.bits get() = AudioParameters.bits(bitsPerSampleMask)
internal val CodecCapability.channels get() = AudioParameters.channels(channelModeMask)

internal data class ParameterSelection(
    val sampleRate: Int?,
    val bitsPerSample: Int?,
    val channelMode: Int?,
)

/** Only explicit preferences are kept in the draft. A missing preference follows live output. */
internal data class HomeEditor(
    val deviceAddress: String? = null,
    val codecId: CodecId? = null,
    val sampleRate: Int? = null,
    val bitsPerSample: Int? = null,
    val channelMode: Int? = null,
    val ldacQuality: LdacQuality? = null,
) : Serializable {
    val hasAudioIntent: Boolean
        get() = codecId != null || sampleRate != null || bitsPerSample != null || channelMode != null || ldacQuality != null

    fun capability(actual: CodecState?, capabilities: List<CodecCapability>): CodecCapability? {
        val key = (codecId ?: actual?.id)?.key ?: return null
        val rows = capabilities.filter { it.id.key == key }
        val first = rows.firstOrNull() ?: return null
        // The union is for the options UI, not proof that an individual combination is supported.
        return rows.drop(1).fold(first) { merged, row ->
            merged.copy(
                sampleRateMask = merged.sampleRateMask or row.sampleRateMask,
                bitsPerSampleMask = merged.bitsPerSampleMask or row.bitsPerSampleMask,
                channelModeMask = merged.channelModeMask or row.channelModeMask,
            )
        }
    }

    fun selection(actual: CodecState?, capability: CodecCapability): ParameterSelection {
        val sameCodec = capability.id.key == actual?.id?.key
        return ParameterSelection(
            capability.rates.resolve(sampleRate, actual?.sampleRate, sameCodec),
            capability.bits.resolve(bitsPerSample, actual?.bitsPerSample, sameCodec),
            capability.channels.resolve(channelMode, actual?.channelMode, sameCodec),
        )
    }

    fun request(actual: CodecState?, capabilities: List<CodecCapability>): CodecRequest? {
        val capability = capability(actual, capabilities) ?: return null
        val selected = selection(actual, capability)
        return CodecRequest(
            capability.id, selected.sampleRate ?: return null, selected.bitsPerSample ?: 0,
            selected.channelMode ?: 0, ldacQuality,
        ).takeIf { CodecRules.valid(it, capabilities) }
    }
}

private fun List<Int>.resolve(preference: Int?, observed: Int?, sameCodec: Boolean): Int? {
    // Keep explicit values for request validation; zero from a loaded profile is a wildcard.
    val resolved = when {
        preference != null -> preference
        sameCodec -> observed
        else -> observed?.takeIf { it in this } ?: firstOrNull()
    }
    return resolved?.takeUnless { it == 0 }
}
