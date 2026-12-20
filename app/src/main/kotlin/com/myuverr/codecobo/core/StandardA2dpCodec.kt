// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.annotation.SuppressLint
import android.bluetooth.BluetoothCodecType

// These standard identities must not be reinterpreted as LHDC from a platform name.
@SuppressLint("InlinedApi")
internal fun isStandardExtendedA2dpCodec(id: CodecId.Extended): Boolean =
    LdacQuality.supports(id) || when (id.id) {
        BluetoothCodecType.CODEC_ID_SBC, BluetoothCodecType.CODEC_ID_AAC,
        BluetoothCodecType.CODEC_ID_APTX, BluetoothCodecType.CODEC_ID_APTX_HD,
        BluetoothCodecType.CODEC_ID_OPUS -> true
        else -> false
    }
