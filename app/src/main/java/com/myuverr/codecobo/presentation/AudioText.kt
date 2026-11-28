// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.presentation

import android.bluetooth.BluetoothCodecConfig.*
import android.content.res.Resources
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality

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

    fun bitsLabel(bits: Int): String = when (bits) {
        BITS_PER_SAMPLE_16 -> resources.getString(R.string.audio_bits_format, "16")
        BITS_PER_SAMPLE_24 -> resources.getString(R.string.audio_bits_format, "24")
        BITS_PER_SAMPLE_32 -> resources.getString(R.string.audio_bits_format, "32")
        else -> resources.getString(R.string.audio_bits_unknown)
    }

    fun channelLabel(channel: Int): String = resources.getString(when (channel) {
        CHANNEL_MODE_MONO -> R.string.audio_channel_mono
        CHANNEL_MODE_STEREO -> R.string.audio_channel_stereo
        else -> R.string.audio_channel_unknown
    })

    fun policyLabel(quality: LdacQuality): String = resources.getString(when (quality) {
        LdacQuality.QUALITY -> R.string.audio_policy_quality
        LdacQuality.BALANCED -> R.string.audio_policy_balanced
        LdacQuality.CONNECTION -> R.string.audio_policy_connection
        LdacQuality.ADAPTIVE -> R.string.audio_policy_adaptive
    })

    private fun observedPolicy(value: CodecState): String? {
        if (!LdacQuality.supports(value.id)) return null
        return LdacQuality.observe(value)?.let(::policyLabel)
            ?: resources.getString(if (LdacQuality.isDefault(value)) R.string.audio_policy_default else R.string.audio_policy_unknown)
    }

    fun details(value: CodecState): String = details(value.bitsPerSample, value.channelMode, observedPolicy(value))

    fun details(value: CodecRequest): String = details(value.bitsPerSample, value.channelMode,
        value.ldacQuality?.let(::policyLabel))

    private fun details(bits: Int, channel: Int, quality: String?): String = buildList {
        if (AudioParameters.isBitDepth(bits)) add(bitsLabel(bits))
        if (AudioParameters.isChannel(channel)) add(channelLabel(channel))
        if (quality != null) add(quality)
    }.joinToString(resources.getString(R.string.audio_field_separator))

    fun suffix(value: CodecState): String = suffix(details(value))

    fun suffix(value: CodecRequest): String = suffix(details(value))

    private fun suffix(text: String): String =
        if (text.isEmpty()) "" else resources.getString(R.string.audio_detail_suffix, text)

    fun codecLine(codecName: String, value: CodecState): String =
        codecName + resources.getString(R.string.audio_field_separator) + rate(value.sampleRate) + suffix(value)
}
