// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.bluetooth.BluetoothCodecConfig
import java.io.Serializable

internal const val LHDC_ADAPTIVE_LEVEL = 9

private val v34Bitrates = mapOf(
    0 to 64, 1 to 128, 2 to 192, 3 to 256, 4 to 320, 5 to 400, 6 to 500, 7 to 900,
    LHDC_ADAPTIVE_LEVEL to null,
)

enum class LhdcCodec(private val bitrates: Map<Int, Int?> = emptyMap()) {
    V1, LL, V1_LL, V2, UNKNOWN,
    V34(v34Bitrates),
    V5(v34Bitrates + mapOf(1 to 160, 8 to 1000));

    internal val levels = bitrates.keys.sorted()
    internal val supportsBitrate get() = bitrates.isNotEmpty()

    /** For a valid protocol level; null denotes adaptive bitrate. */
    internal fun nominalBitrateKbps(level: Int): Int? = bitrates.getValue(level)

    /** V5 negotiates its command tag with the stack; V3/4 always use [STANDARD_TAG]. */
    internal val negotiatesTag get() = this == V5

    internal fun accepts(level: Int): Boolean = level in bitrates

    internal fun tag(word: Long): Long? = (word and TAG_MASK).takeIf {
        when (this) {
            V34 -> it == STANDARD_TAG
            V5 -> it == STANDARD_TAG || it == ALTERNATE_TAG
            else -> false
        }
    }

    internal fun decode(word: Long): LhdcQuality? {
        val level = (word and LEVEL_MASK).toInt()
        return tag(word)?.takeIf { accepts(level) }?.let { LhdcQuality(this, level, it) }
    }

    internal fun validTag(value: Long): Boolean = tag(value) == value

    companion object {
        internal const val STANDARD_TAG = 0x8000L
        private const val ALTERNATE_TAG = 0x4000L
        private const val TAG_MASK = 0xC000L
        private const val LEVEL_MASK = 0xFFL
        internal const val QUALITY_MASK = TAG_MASK or LEVEL_MASK

        internal fun isUnspecified(word: Long): Boolean = word and QUALITY_MASK == 0L

        // Savitech vendor codec IDs, including the low 32 bits reported by some stacks.
        internal fun fromId(id: CodecId?): LhdcCodec? = when ((id as? CodecId.Extended)?.id) {
            0x484C053AFFL -> V1
            0x4C4C053AFFL -> LL
            0x4C053AFFL -> V1_LL
            0x4C32053AFFL, 0x32053AFFL -> V2
            0x4C33053AFFL, 0x33053AFFL -> V34
            0x4C35053AFFL, 0x35053AFFL -> V5
            else -> null
        }

        private const val FAMILY = """(?<![\p{L}\p{N}])LHDC"""
        private const val SPACE = """[\s\p{Z}]*"""
        private val versionName = Regex(
            """$FAMILY${SPACE}V$SPACE(3(?:$SPACE/${SPACE}V?${SPACE}4)?|4|5)(?![\p{L}\p{N}]|$SPACE[/\p{N}])""",
            RegexOption.IGNORE_CASE,
        )
        private val familyName = Regex("""$FAMILY(?![\p{L}\p{N}])|$FAMILY(?=V\p{N})""", RegexOption.IGNORE_CASE)

        internal fun identify(id: CodecId?, systemName: String?): LhdcCodec? =
            fromId(id) ?: if (allowsNameFallback(id)) fromName(systemName) else null

        internal fun canBe(id: CodecId, version: LhdcCodec): Boolean =
            fromId(id)?.let { it == version } ?: allowsNameFallback(id)

        @Suppress("DEPRECATION") // Compare protocol constants without looking up platform fields.
        private fun allowsNameFallback(id: CodecId?): Boolean = when (id) {
            null -> false
            // OEM-specific legacy indices above LDAC do not reliably identify a codec.
            is CodecId.Legacy -> id.type > BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC &&
                CodecId.legacyOrNull(id.type) != null
            is CodecId.Extended -> !isStandardExtendedA2dpCodec(id)
        }

        private fun fromName(name: String?): LhdcCodec? {
            name ?: return null
            val version = versionName.find(name)?.groupValues?.get(1)
            return when {
                version == "5" -> V5
                version != null -> V34
                familyName.containsMatchIn(name) -> UNKNOWN
                else -> null
            }
        }
    }
}

internal val CodecState.v5Tag: Long? get() = lhdcTag.takeIf { lhdc == LhdcCodec.V5 }

internal fun CodecRequest.observedLhdcTag(actual: CodecState?): Long? =
    actual?.takeIf { it.id?.key == id.key && it.lhdc == lhdcQuality?.codec }?.lhdcTag

internal fun CodecRequest.withLhdcTag(
    actual: CodecState?,
    sessionTag: Long? = null,
    saved: CodecRequest? = null,
): CodecRequest {
    val quality = lhdcQuality?.takeIf { it.codec.negotiatesTag } ?: return this
    val savedTag = saved?.takeIf { it.id.key == id.key && it.lhdcQuality?.codec == quality.codec }
        ?.lhdcQuality?.tag
    val tag = observedLhdcTag(actual)
        ?: sessionTag?.takeIf(quality.codec::validTag)
        ?: quality.tag?.takeIf(quality.codec::validTag)
        ?: savedTag?.takeIf(quality.codec::validTag)
    return if (quality.tag == tag) this else copy(lhdcQuality = quality.copy(tag = tag))
}

/** A bitrate requirement may be edited before the stack's command tag is known. */
data class LhdcQuality(val codec: LhdcCodec, val level: Int, val tag: Long? = null) : Serializable {
    internal fun matches(observed: LhdcQuality?): Boolean =
        observed != null && codec == observed.codec && level == observed.level

    internal fun applyTo(base: CodecSpecific): CodecSpecific? = encodedWord()?.let {
        base.copy(one = (base.one and LhdcCodec.QUALITY_MASK.inv()) or it)
    }

    internal fun encodedWord(): Long? = tag?.takeIf { codec.validTag(it) && codec.accepts(level) }
        ?.or(level.toLong())
}
