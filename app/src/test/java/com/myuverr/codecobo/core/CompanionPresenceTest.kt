// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.core.CompanionPresence.Transport.CLASSIC
import com.myuverr.codecobo.core.CompanionPresence.Transport.LE
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPresenceTest {
    @Test fun `classic loss requests a codec check even when LE keeps the association present`() {
        val presence = CompanionPresence()
        presence.record(1, LE, true)
        presence.record(1, CLASSIC, true)
        assertNull(presence.record(1, CLASSIC, true))

        val classicFall = checkNotNull(presence.record(1, CLASSIC, false))
        assertTrue(classicFall.present)
        assertTrue(classicFall.checkCodec)
        assertNull(presence.record(1, CLASSIC, false))

        val leFall = checkNotNull(presence.record(1, LE, false))
        assertFalse(leFall.present)
        assertTrue(leFall.checkCodec)
    }
}
