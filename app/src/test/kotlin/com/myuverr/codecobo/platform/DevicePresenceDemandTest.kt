// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.DeviceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePresenceDemandTest {
    private val address = "AA:BB:CC:DD:EE:01"
    @Test fun `unknown codec facts do not block known volume or status demand`() {
        val knownVolume = DevicePresence.demand(false, null, address, true)
        assertTrue(knownVolume.observes())
        assertTrue(knownVolume.unknown())
        assertNull(DevicePresence.publishedCodecDemand(false, null, address))

        val noVolume = DevicePresence.demand(false, null, address, false)
        assertFalse(noVolume.observes())
        assertTrue(noVolume.unknown())

        val status = DevicePresence.demand(true, null, address, false)
        assertTrue(status.observes())
        assertFalse(status.unknown())
    }

    @Test fun `known restore demand needs the enabled profile for this address and no pause`() {
        val profile = DeviceProfile(address, "Headphones", "AAC", CodecRequest(CodecId.Legacy(1), 2), true, 1)
        val active = ProfileFacts(listOf(profile), paused = false)
        val paused = active.copy(paused = true)
        val disabled = active.copy(profiles = listOf(profile.copy(enabled = false)))

        assertEquals(true, DevicePresence.publishedCodecDemand(false, active, address))
        assertEquals(false, DevicePresence.publishedCodecDemand(false, active, "AA:BB:CC:DD:EE:02"))
        assertEquals(false, DevicePresence.publishedCodecDemand(false, paused, address))
        assertEquals(false, DevicePresence.publishedCodecDemand(false, disabled, address))
        assertEquals(true, DevicePresence.publishedCodecDemand(true, paused, address))
    }
}
