// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.bluetooth.BluetoothCodecConfig.*

object AudioParameters {
    private val rates = mapOf(
        SAMPLE_RATE_44100 to 44_100, SAMPLE_RATE_48000 to 48_000, SAMPLE_RATE_88200 to 88_200,
        SAMPLE_RATE_96000 to 96_000, SAMPLE_RATE_176400 to 176_400, SAMPLE_RATE_192000 to 192_000,
    )
    private val bitDepths = mapOf(BITS_PER_SAMPLE_16 to 16, BITS_PER_SAMPLE_24 to 24, BITS_PER_SAMPLE_32 to 32)
    private val channelCounts = mapOf(CHANNEL_MODE_MONO to 1, CHANNEL_MODE_STEREO to 2)

    fun rates(mask: Int): List<Int> = rates.keys.filter { mask and it != 0 }
    fun bits(mask: Int): List<Int> = bitDepths.keys.filter { mask and it != 0 }
    fun channels(mask: Int): List<Int> = channelCounts.keys.filter { mask and it != 0 }
    fun isRate(value: Int): Boolean = value in rates
    fun isBitDepth(value: Int): Boolean = value in bitDepths
    fun isChannel(value: Int): Boolean = value in channelCounts
    internal fun channelCount(value: Int): Int? = channelCounts[value]
    internal fun rateHz(value: Int): Int? = rates[value]
    internal fun bitDepth(value: Int): Int? = bitDepths[value]
}
