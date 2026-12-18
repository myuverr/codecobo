// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreSessionTest {
    @Test
    fun enablingANewRevisionHandlesItForThisSessionButNotForTheNextConnection() {
        val address = "AA:BB:CC:DD:EE:FF"
        val enabledRevision = 3L
        val connected = StoredSession(address, connected = true, generation = 4)

        assertFalse(connected.handled(enabledRevision).pending(enabledRevision))
        assertFalse(StoredSession(address, connected = false, generation = 5).pending(enabledRevision))
        assertTrue(StoredSession(address, connected = true, generation = 6).pending(enabledRevision))
    }
}
