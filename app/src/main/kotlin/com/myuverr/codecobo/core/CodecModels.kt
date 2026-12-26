// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.annotation.SuppressLint
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecType
import java.io.Serializable

sealed interface CodecId : Serializable {
    data class Legacy(val type: Int) : CodecId
    data class Extended(val id: Long) : CodecId

    @Suppress("DEPRECATION") // The old LDAC representation still comes from Android 15.
    val key: CodecId
        get() = when (this) {
            // Android 15 sign-extends the old LDAC constant; later stacks report the unsigned value.
            is Extended -> if (id == BluetoothCodecType.CODEC_ID_LDAC) SONY_LDAC else this
            is Legacy -> this
        }

    val rawValue: Long
        get() = when (this) {
            is Legacy -> type.toLong()
            is Extended -> id
        }

    companion object {
        @SuppressLint("InlinedApi") // A compile-time protocol value, not a runtime field lookup.
        internal val SONY_LDAC = Extended(BluetoothCodecType.CODEC_ID_SONY_LDAC)

        @Suppress("DEPRECATION") // The invalid native index remains part of the platform contract.
        internal fun legacyOrNull(type: Int): Legacy? =
            if (type >= 0 && type != BluetoothCodecConfig.SOURCE_CODEC_TYPE_INVALID) Legacy(type) else null
    }
}

data class CodecCapability(
    val id: CodecId,
    val sampleRateMask: Int,
    val bitsPerSampleMask: Int,
    val channelModeMask: Int,
    val systemName: String? = null,
) {
    internal val lhdc = LhdcCodec.identify(id, systemName)
    internal val ldacPolicies get() = LdacQuality.entries.takeIf { LdacQuality.supports(id) }.orEmpty()
    internal val lhdcBitrateCodec get() = lhdc?.takeIf { it.supportsBitrate }
    internal val lhdcLevels get() = lhdcBitrateCodec?.levels.orEmpty()

    internal fun supports(request: CodecRequest, allowUnknown: Boolean = false): Boolean {
        fun covers(mask: Int, value: Int?) = value == null || mask and value == value || allowUnknown && mask == 0
        return id.key == request.id.key &&
            (request.ldacPolicy == null || LdacQuality.supports(id)) &&
            (request.lhdcQuality == null || lhdc == request.lhdcQuality.codec ||
                allowUnknown && (lhdc == null || lhdc == LhdcCodec.UNKNOWN)) &&
            covers(sampleRateMask, request.sampleRate) &&
            covers(bitsPerSampleMask, request.specifiedBitDepth) &&
            covers(channelModeMask, request.specifiedChannelMode)
    }
}

data class CodecSpecific(
    val one: Long = 0,
    val two: Long = 0,
    val three: Long = 0,
    val four: Long = 0,
)

data class CodecState(
    val id: CodecId?,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val channelMode: Int,
    val specific: CodecSpecific = CodecSpecific(),
    val systemName: String? = null,
) {
    internal val lhdc = LhdcCodec.identify(id, systemName)
    internal val lhdcTag = lhdc?.tag(specific.one)
    internal val lhdcQuality = lhdc?.decode(specific.one)
    internal val ldacPolicy = LdacQuality.observe(this)
}

data class CodecRequest(
    val id: CodecId,
    val sampleRate: Int,
    val bitsPerSample: Int = 0,
    val channelMode: Int = 0,
    val ldacPolicy: LdacQuality? = null,
    val lhdcQuality: LhdcQuality? = null,
) : Serializable

// Zero leaves the field unconstrained in a request, not in an output or a capability row.
internal val CodecRequest.specifiedBitDepth get() = bitsPerSample.takeUnless { it == 0 }
internal val CodecRequest.specifiedChannelMode get() = channelMode.takeUnless { it == 0 }

data class DeviceProfile(
    val address: String,
    val name: String,
    val codecName: String,
    val request: CodecRequest,
    val enabled: Boolean,
    val revision: Long,
)
