// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.presentation

import com.myuverr.codecobo.core.LhdcCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioTextTest {
    @Test
    fun formatsNominalLevelsUsingTheTargetLhdcVersion() {
        assertEquals(128, lhdcBitrateKbps(LhdcCodec.V34, 1))
        assertEquals(160, lhdcBitrateKbps(LhdcCodec.V5, 1))
        assertEquals(1000, lhdcBitrateKbps(LhdcCodec.V5, 8))
        assertNull(lhdcBitrateKbps(LhdcCodec.V5, 9))
    }
}
