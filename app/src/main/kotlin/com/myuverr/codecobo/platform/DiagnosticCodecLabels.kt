// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.LhdcCodec

/** Renders retained evidence; a raw codec ID alone cannot supply a display name. */
internal fun diagnosticCodecLabels(prefix: String, fields: Map<String, Any?>): Map<String, Any> = buildMap {
    val observed = when (val identity = fields["${prefix}_lhdc"]) {
        is LhdcCodec -> identity
        is String -> LhdcCodec.entries.find { it.name == identity }
        else -> null
    }
    val name = if (observed == LhdcCodec.UNKNOWN) "LHDC (version unknown)" else CodecNames.lhdcVersionName(observed)
    if (name != null) put("${prefix}_codec_name", name)

    fun mask(name: String) = (fields["${prefix}_$name"] as? Long)?.let { it.toInt().takeIf { n -> n.toLong() == it } }
    mask("rate_mask")?.let(AudioParameters::rateHz)?.let { put("${prefix}_rate_hz", it) }
    mask("depth_mask")?.let(AudioParameters::bitDepth)?.let { put("${prefix}_bits_per_sample", it) }
    mask("channel_mask")?.let(AudioParameters::channelCount)?.let { put("${prefix}_channel_count", it) }
}
