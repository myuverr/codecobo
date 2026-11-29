// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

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
}
