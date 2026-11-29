// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.bluetooth.BluetoothCodecConfig

enum class LdacQuality(val code: Long) {
    QUALITY(1000),
    BALANCED(1001),
    CONNECTION(1002),
    ADAPTIVE(1003);

    fun applyTo(base: CodecSpecific): CodecSpecific = base.copy(one = code)

    internal fun matches(actual: CodecState): Boolean = observe(actual) == this

    companion object {
        @Suppress("DEPRECATION") // API 33–34 identify LDAC by the platform's legacy type.
        fun supports(id: CodecId?): Boolean =
            id?.key == CodecId.SONY_LDAC || id == CodecId.Legacy(BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)

        fun decode(code: Long): LdacQuality? = entries.firstOrNull { it.code == code }

        fun observe(actual: CodecState?): LdacQuality? =
            actual?.takeIf { supports(it.id) }?.specific?.one?.let(::decode)

        fun isDefault(actual: CodecState): Boolean = supports(actual.id) && actual.specific.one == 0L
    }
}
