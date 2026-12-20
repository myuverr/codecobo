// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.bluetooth.BluetoothCodecType
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcQuality
import org.junit.Assert.*
import org.junit.Test

class DiagnosticCodecLabelsTest {
    private val v5 = CodecId.Extended(0x35053AFF)
    private val v34 = CodecId.Extended(0x33053AFF)

    @Test fun `current and retained target facts carry the same tuning and units`() {
        val request = CodecRequest(v5, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 1, 0x4000))
        val fields = diagnosticFields { target(request) }
        val history = DiagnosticFields.decode(fields.encode())
        assertEquals(LhdcCodec.V5, fields.values()["target_lhdc"])
        assertEquals("V5", history["target_lhdc"])
        assertEquals(diagnosticCodecLabels("target", fields.values()), diagnosticCodecLabels("target", history))
        assertEquals(v5.rawValue, history["target_codec_id"])
        assertEquals(160L, history["target_lhdc_nominal_kbps"])
        assertEquals("fixed", history["target_lhdc_mode"])
        assertEquals(0x4000L, history["target_lhdc_tag"])
        assertEquals(mapOf(
            "target_codec_name" to "LHDC V5", "target_rate_hz" to 48_000,
            "target_bits_per_sample" to 16, "target_channel_count" to 2,
        ), diagnosticCodecLabels("target", history))
    }

    @Test fun `history uses the captured LHDC identity rather than arbitrary names or raw IDs`() {
        for (id in listOf(CodecId.Legacy(5), CodecId.Legacy(6), CodecId.Extended(9_000_000_000))) {
            assertFalse(diagnosticCodecLabels("actual", actual(id)).containsKey("actual_codec_name"))
            val identified = actual(id, 0x4001, "Vendor LHDC V5")
            assertEquals("LHDC V5", diagnosticCodecLabels("actual", identified)["actual_codec_name"])
            assertEquals(160L, identified["actual_lhdc_nominal_kbps"])
        }
        val opus = actual(CodecId.Extended(BluetoothCodecType.CODEC_ID_OPUS), 0x4001, "LHDC V5")
        assertFalse(diagnosticCodecLabels("actual", opus).containsKey("actual_codec_name"))
        assertFalse(opus.containsKey("actual_lhdc"))
        assertEquals("LHDC V5", diagnosticCodecLabels("actual", actual(v5, 0x4001, "LHDC V3"))["actual_codec_name"])
        val unknown = actual(CodecId.Legacy(5), 0x8001, "LHDC")
        assertEquals("LHDC (version unknown)", diagnosticCodecLabels("actual", unknown)["actual_codec_name"])
        assertFalse(unknown.containsKey("actual_lhdc_nominal_kbps"))
    }

    @Suppress("DEPRECATION")
    @Test fun `retention distinguishes default unspecified unknown fixed and adaptive without retaining private words`() {
        for (id in listOf(CodecId.Legacy(4), CodecId.Extended(BluetoothCodecType.CODEC_ID_LDAC), CodecId.SONY_LDAC)) {
            assertEquals("DEFAULT", actual(id)["actual_ldac"])
            assertEquals("ADAPTIVE", actual(id, 1003)["actual_ldac"])
            val unknown = actual(id, 999)
            assertTrue(unknown.containsKey("actual_ldac"))
            assertNull(unknown["actual_ldac"])
            assertFalse(unknown.containsValue(999L))
        }
        assertEquals("unspecified", actual(v5, 0x2300)["actual_lhdc_mode"])
        assertEquals("adaptive", actual(v5, 0x8009)["actual_lhdc_mode"])
        val unknown = actual(v34, 0x8008)
        assertTrue(unknown.containsKey("actual_lhdc_mode"))
        assertNull(unknown["actual_lhdc_mode"])
        assertEquals(0x8000L, unknown["actual_lhdc_tag"])
        assertFalse(unknown.containsKey("actual_lhdc_nominal_kbps"))
        assertFalse(unknown.containsValue(0x8008L))
        assertTrue(diagnosticCodecLabels("actual", actual(CodecId.Legacy(47))).isEmpty())
    }

    private fun actual(id: CodecId, word: Long = 0, echo: String? = null) = DiagnosticFields.decode(
        diagnosticFields { actual(CodecState(id, 3, 99, 3, CodecSpecific(one = word), echo)) }.encode(),
    )
}
