// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StoredProfileTest {
    private fun row(request: CodecRequest) =
        StoredProfile.from("AA:BB:CC:DD:EE:FF", "Headphones", "Not a codec identity", request, true, 1)

    @Test
    fun keepsTheExistingColumnEncodingForBothPropertiesAndNameIdentifiedLhdc() {
        val bitrate = LhdcQuality(LhdcCodec.V5, 0, 0x4000)
        val cases = listOf(
            CodecRequest(CodecId.Legacy(4), 2, ldacPolicy = LdacQuality.BALANCED) to 1001L,
            CodecRequest(CodecId.Extended(0x4C35053AFF), 2, lhdcQuality = bitrate) to 0x4000L,
            CodecRequest(CodecId.Legacy(19), 2, lhdcQuality = bitrate) to 0x24000L,
        )
        for ((target, encoded) in cases) {
            val stored = checkNotNull(row(target))
            assertEquals(encoded, stored.quality)
            assertEquals(target, stored.profile()?.request)
        }
    }

    @Test
    fun unconfirmedBitrateCannotBePersisted() {
        val request = CodecRequest(CodecId.Legacy(19), 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 0))
        assertNull(row(request))
    }

    @Test
    fun aVersionMarkerCannotOverrideAnEstablishedOtherCodecIdentity() {
        val saved = checkNotNull(row(CodecRequest(CodecId.Legacy(4), 2)))
        assertNull(saved.copy(quality = 0x28006L).profile())
    }
}
