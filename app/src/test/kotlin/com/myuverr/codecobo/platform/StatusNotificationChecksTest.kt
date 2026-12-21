// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusNotificationChecksTest {
    @Test fun `old results cannot act while disabled or after a restart before the new check applies`() {
        for (enabledEpoch in listOf(null, 2L)) {
            val owner = Checks()
            for (visible in listOf(allowed, denied, unavailable)) {
                assertFalse(owner.apply(owner.read(visible), enabledEpoch = enabledEpoch))
            }
            assertTrue(owner.effects.isEmpty())
        }
    }

    @Test fun `permission denial and an unavailable query select different effects`() {
        val owner = Checks()
        assertFalse(owner.apply(owner.read(denied)))
        assertFalse(owner.apply(owner.read(unavailable)))
        assertEquals(listOf("denied", "unavailable: manager unavailable"), owner.effects)
    }

    @Test fun `a qualified wakeup carries the checked epoch and returns the dispatch result`() {
        val owner = Checks()
        assertFalse(owner.apply(owner.read(allowed), dispatched = false))
        assertEquals(listOf("wakeup 1"), owner.effects)
    }

    @Test fun `an older result cannot undo a newer applied result in the same epoch`() {
        for (older in listOf(denied, unavailable)) {
            val owner = Checks()
            val late = owner.read(older)
            assertTrue(owner.apply(owner.read(allowed)))
            assertFalse(owner.apply(late))
            assertEquals(listOf("wakeup 1"), owner.effects)
        }

        val owner = Checks()
        val late = owner.read(allowed)
        assertFalse(owner.apply(owner.read(unavailable)))
        assertFalse(owner.apply(late))
        assertEquals(listOf("unavailable: manager unavailable"), owner.effects)
    }

    @Test fun `a rejected newer result does not suppress an older eligible wakeup`() {
        for (visibility in listOf(denied, unavailable)) {
            val owner = Checks()
            val wakeup = owner.read(allowed)
            assertFalse(owner.apply(owner.read(visibility), connectionCurrent = false))
            assertTrue(owner.apply(wakeup))
            assertEquals(listOf("wakeup 1"), owner.effects)
        }
    }

    @Test fun `a wakeup needs a current receipt but not current connection evidence`() {
        val owner = Checks()
        val wakeup = owner.read(allowed)
        assertFalse(owner.apply(owner.read(allowed), requestCurrent = false))
        assertTrue(owner.apply(wakeup, connectionCurrent = false))
        assertEquals(listOf("wakeup 1"), owner.effects)
    }

    @Test fun `a connection failure shares result ordering with permission checks`() {
        val owner = Checks()
        val old = owner.begin()
        assertTrue(owner.apply(owner.read(allowed)))
        assertFalse(owner.recordFailure(old))
        assertTrue(owner.recordFailure(owner.begin()))
        assertEquals(listOf("wakeup 1", "connection error"), owner.effects)
    }

    private class Checks {
        private val checks = StatusNotificationChecks()
        val effects = mutableListOf<String>()

        fun read(visible: () -> Boolean) = checks.read(1, visible)

        fun begin() = checks.begin(1)

        fun apply(
            refresh: StatusNotificationChecks.Refresh,
            enabledEpoch: Long? = 1,
            requestCurrent: Boolean = true,
            connectionCurrent: Boolean = true,
            dispatched: Boolean = true,
        ): Boolean = checks.applyRefresh(
            refresh, enabledEpoch, { requestCurrent }, { connectionCurrent },
            allowed = { effects += "wakeup $it"; dispatched },
            denied = { effects += "denied" },
            unavailable = { effects += "unavailable: ${it.message}" },
        )

        fun recordFailure(ticket: StatusNotificationChecks.Ticket): Boolean = checks.apply(ticket, 1, { true }) {
            effects += "connection error"
            true
        }
    }

    private companion object {
        val allowed: () -> Boolean = { true }
        val denied: () -> Boolean = { false }
        val unavailable: () -> Boolean = { error("manager unavailable") }
    }
}
