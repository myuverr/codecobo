// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodecNamesTest {
    @Test
    fun usesPlatformLabelsWithoutInferringCodecIdentity() {
        assertEquals("LHDCV5", CodecNames.usableName(" LHDCV5 "))
        assertEquals("OEM codec", CodecNames.usableName("OEM codec"))
    }

    @Test
    fun unavailableOrPlaceholderNamesAreEligibleForNumericFallback() {
        for (name in listOf(null, " ", "Unknown", "INVALID CODEC", "UNKNOWN CODEC(6)")) {
            assertNull(CodecNames.usableName(name))
        }
    }

    @Test
    fun lhdcVendorIdsUseCanonicalNames() {
        val names = listOf(
            0x484C053AFFL to "LHDC V1",
            0x4C4C053AFFL to "LHDC LL",
            0x4C053AFFL to "LHDC V1/LL",
            0x4C32053AFFL to "LHDC V2",
            0x32053AFFL to "LHDC V2",
            0x4C33053AFFL to "LHDC V3/4",
            0x33053AFFL to "LHDC V3/4",
            0x4C35053AFFL to "LHDC V5",
            0x35053AFFL to "LHDC V5",
        )
        for ((id, name) in names) {
            assertEquals(name, CodecNames.lhdcName(CodecId.Extended(id)))
        }
    }

    @Test
    fun lhdcNamesMatchTheFullIdInTheExtendedDomain() {
        // Same low 32 bits as 0x4C33053AFF, but a different full ID.
        assertNull(CodecNames.lhdcName(CodecId.Extended(0x4D33053AFFL)))
        // Same number as 0x33053AFF, but a legacy index rather than a vendor ID.
        assertNull(CodecNames.lhdcName(CodecId.Legacy(0x33053AFF)))
    }
}
