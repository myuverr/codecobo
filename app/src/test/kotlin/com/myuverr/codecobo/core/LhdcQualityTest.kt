// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import android.bluetooth.BluetoothCodecType.CODEC_ID_OPUS
import org.junit.Assert.*
import org.junit.Test

class LhdcQualityTest {
    private val v5 = CodecId.Extended(0x4C35053AFF)
    private val v34 = CodecId.Extended(0x33053AFF)
    private val oem = CodecId.Legacy(18)

    private fun observed(word: Long, id: CodecId = v5) = CodecState(id, 2, 1, 2, CodecSpecific(one = word))

    @Test
    fun distinguishesLowestAdaptiveUnspecifiedAndUnknown() {
        assertEquals(LhdcQuality(LhdcCodec.V5, 0, 0x4000), observed(0x4000).lhdcQuality)
        assertEquals(LhdcQuality(LhdcCodec.V5, 9, 0x8000), observed(0x8009).lhdcQuality)
        assertTrue(LhdcCodec.isUnspecified(0x2300))
        assertFalse(LhdcCodec.isUnspecified(0x8000))
        for (word in listOf(0L, 6L, 0x800AL, 0xC006L)) assertNull(observed(word).lhdcQuality)
        for (word in listOf(0x4006L, 0x8008L)) assertNull(observed(word, v34).lhdcQuality)
        assertEquals(0x8000L, observed(0x8008, v34).lhdcTag)
    }

    @Test
    fun recognizesExplicitVersionsInRawNamesWhenTheIdIsAmbiguous() {
        for (name in listOf("LHDC V3", "LHDCV4", "Savitech® LHDC V3/V4™", "lhdc v3/4")) {
            assertEquals(name, LhdcCodec.V34, LhdcCodec.identify(oem, name))
        }
        assertEquals(LhdcCodec.V5, LhdcCodec.identify(oem, "lhdc\tv5"))
        for (name in listOf("LHDC V50", "LHDC V5x", "LHDCV3/V50", "LHDC V2", "LHDC LL", "LHDC")) {
            assertTrue(name, CodecCapability(oem, 2, 1, 2, name).lhdcLevels.isEmpty())
        }
        assertNull(LhdcCodec.identify(oem, "NotLHDC V5"))
    }

    @Test
    fun anEstablishedIdentityTakesPrecedenceOverTheRawName() {
        assertEquals(LhdcCodec.V5, LhdcCodec.identify(v5, "LHDC V3"))
        assertEquals(LhdcCodec.V34, LhdcCodec.identify(v34, "LHDC V5"))
        assertEquals(LhdcCodec.V2, LhdcCodec.identify(CodecId.Extended(0x4C32053AFF), "LHDC V5"))
        for (id in listOf(aac48Request.id, CodecId.Legacy(4), CodecId.Extended(2), CodecId.SONY_LDAC)) {
            assertNull(LhdcCodec.identify(id, "LHDC V5"))
        }
    }

    @Test
    fun onlyEligibleIdentitiesCanUseNameFallback() {
        val opus = CodecId.Extended(CODEC_ID_OPUS)
        assertNull(LhdcCodec.identify(opus, "LHDC V5"))
        assertFalse(LhdcCodec.canBe(opus, LhdcCodec.V5))
        assertEquals(LhdcCodec.V5, LhdcCodec.identify(v5, null))
        assertEquals(LhdcCodec.V5, LhdcCodec.identify(v5, "LHDC V3"))
        assertEquals(LhdcCodec.V34, LhdcCodec.identify(oem, "LHDC V3"))
        assertEquals(LhdcCodec.UNKNOWN, LhdcCodec.identify(oem, "LHDC"))
        assertNull(LhdcCodec.identify(oem, null))
        assertNull(LhdcCodec.identify(null, "LHDC V5"))
    }

    @Test
    fun optionsAreProtocolLevelsNotAnObservedTagOrCapabilityProbe() {
        assertEquals((0..7) + 9, CodecCapability(v34, 2, 1, 2).lhdcLevels)
        assertEquals((0..9).toList(), CodecCapability(v5, 2, 1, 2).lhdcLevels)
    }

    @Test
    fun nominalBitrateIsDefinedForEachSupportedProtocolLevel() {
        assertEquals(listOf(64, 128, 192, 256, 320, 400, 500, 900, null),
            LhdcCodec.V34.levels.map(LhdcCodec.V34::nominalBitrateKbps))
        assertEquals(listOf(64, 160, 192, 256, 320, 400, 500, 900, 1000, null),
            LhdcCodec.V5.levels.map(LhdcCodec.V5::nominalBitrateKbps))
    }

    @Test
    fun writingRequiresAValidTagAndPreservesUnrelatedBits() {
        val quality = LhdcQuality(LhdcCodec.V5, 6)
        val base = CodecSpecific(one = 0x358A07, two = 31)
        assertNull(quality.applyTo(base))
        assertNull(quality.copy(tag = 0x4001).applyTo(base))
        assertEquals(base.copy(one = 0x354A06), quality.copy(tag = 0x4000).applyTo(base))
    }
}
