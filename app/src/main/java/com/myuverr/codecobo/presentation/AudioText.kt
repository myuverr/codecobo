// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.presentation

import android.bluetooth.BluetoothCodecConfig.*
import android.content.res.Resources
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LHDC_ADAPTIVE_LEVEL

/** Resource-backed audio presentation shared by Compose and read-only notifications. */
class AudioText(private val resources: Resources) {
    fun rateValue(rate: Int): String = when (rate) {
        SAMPLE_RATE_44100 -> "44.1"
        SAMPLE_RATE_48000 -> "48"
        SAMPLE_RATE_88200 -> "88.2"
        SAMPLE_RATE_96000 -> "96"
        SAMPLE_RATE_176400 -> "176.4"
        SAMPLE_RATE_192000 -> "192"
        SAMPLE_RATE_NONE -> resources.getString(R.string.audio_rate_not_reported)
        else -> resources.getString(R.string.audio_rate_unknown, rate)
    }

    fun rate(rate: Int): String {
        val value = rateValue(rate)
        return if (AudioParameters.isRate(rate)) resources.getString(R.string.audio_rate_format, value) else value
    }

    internal fun bitsValue(bits: Int): String = when (bits) {
        BITS_PER_SAMPLE_16 -> "16"
        BITS_PER_SAMPLE_24 -> "24"
        BITS_PER_SAMPLE_32 -> "32"
        else -> resources.getString(R.string.audio_bits_unknown)
    }

    fun bitsLabel(bits: Int): String {
        val value = bitsValue(bits)
        return if (AudioParameters.isBitDepth(bits))
            resources.getString(R.string.audio_bits_format, value, resources.getString(R.string.audio_bits_unit))
        else value
    }

    fun channelLabel(channel: Int): String = resources.getString(when (channel) {
        CHANNEL_MODE_MONO -> R.string.audio_channel_mono
        CHANNEL_MODE_STEREO -> R.string.audio_channel_stereo
        else -> R.string.audio_channel_unknown
    })

    fun policyLabel(quality: LdacQuality): String = when (quality) {
        LdacQuality.QUALITY -> resources.getString(R.string.audio_policy_quality)
        LdacQuality.BALANCED -> resources.getString(R.string.audio_policy_balanced)
        LdacQuality.CONNECTION -> resources.getString(R.string.audio_policy_connection)
        LdacQuality.ADAPTIVE -> resources.getString(R.string.audio_policy_adaptive)
    }

    internal fun bitrateLabel(kbps: Int): String =
        resources.getString(R.string.audio_bitrate_format, kbps, resources.getString(R.string.audio_bitrate_unit))

    internal fun adaptiveLabel(): String = resources.getString(R.string.audio_policy_adaptive)

    internal fun lhdcLabel(codec: LhdcCodec, level: Int): String =
        lhdcBitrateKbps(codec, level)?.let(::bitrateLabel) ?: adaptiveLabel()

    private fun observedTuning(value: CodecState): String? {
        value.ldacPolicy?.let { return policyLabel(it) }
        value.lhdcQuality?.let { return lhdcLabel(it.codec, it.level) }
        if (value.lhdc?.supportsBitrate == true) {
            return resources.getString(if (LhdcCodec.isUnspecified(value.specific.one))
                R.string.audio_bitrate_unspecified else R.string.audio_bitrate_unknown)
        }
        if (!LdacQuality.supports(value.id)) return null
        return resources.getString(if (LdacQuality.isDefault(value)) R.string.audio_policy_default else R.string.audio_policy_unknown)
    }

    fun details(value: CodecState): String = details(value.bitsPerSample, value.channelMode, observedTuning(value))

    fun details(value: CodecRequest): String = details(value.bitsPerSample, value.channelMode,
        value.ldacPolicy?.let(::policyLabel) ?: value.lhdcQuality?.let { lhdcLabel(it.codec, it.level) })

    private fun details(bits: Int, channel: Int, quality: String?): String = buildList {
        if (AudioParameters.isBitDepth(bits)) add(bitsLabel(bits))
        if (quality != null) add(quality)
        if (AudioParameters.isChannel(channel)) add(channelLabel(channel))
    }.joinToString(resources.getString(R.string.audio_field_separator))

    fun suffix(value: CodecState): String = suffix(details(value))

    fun suffix(value: CodecRequest): String = suffix(details(value))

    private fun suffix(text: String): String =
        if (text.isEmpty()) "" else resources.getString(R.string.audio_detail_suffix, text)

    fun codecLine(codecName: String, value: CodecState): String =
        codecName + resources.getString(R.string.audio_field_separator) + rate(value.sampleRate) + suffix(value)
}

private val nominalLhdcBitrates = listOf(64, 128, 192, 256, 320, 400, 500, 900, 1000)

internal fun lhdcBitrateKbps(codec: LhdcCodec, level: Int): Int? =
    when {
        level == LHDC_ADAPTIVE_LEVEL -> null
        level == 1 && codec == LhdcCodec.V5 -> 160
        else -> nominalLhdcBitrates[level]
    }
