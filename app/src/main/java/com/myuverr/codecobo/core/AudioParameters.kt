// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.bluetooth.BluetoothCodecConfig.*

object AudioParameters {
    private val rates = listOf(SAMPLE_RATE_44100, SAMPLE_RATE_48000, SAMPLE_RATE_88200,
        SAMPLE_RATE_96000, SAMPLE_RATE_176400, SAMPLE_RATE_192000)
    private val bitDepths = listOf(BITS_PER_SAMPLE_16, BITS_PER_SAMPLE_24, BITS_PER_SAMPLE_32)
    private val channelModes = listOf(CHANNEL_MODE_MONO, CHANNEL_MODE_STEREO)

    fun rates(mask: Int): List<Int> = rates.filter { mask and it != 0 }
    fun bits(mask: Int): List<Int> = bitDepths.filter { mask and it != 0 }
    fun channels(mask: Int): List<Int> = channelModes.filter { mask and it != 0 }
    fun isRate(value: Int): Boolean = value in rates
    fun isBitDepth(value: Int): Boolean = value in bitDepths
    fun isChannel(value: Int): Boolean = value in channelModes
}
