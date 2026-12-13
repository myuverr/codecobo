// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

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
}
