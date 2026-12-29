// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.controller.DeviceListStatus
import com.myuverr.codecobo.controller.HomeConnectionReads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A2dpProxyTest {
    private val registrations = mutableListOf<A2dpProxy.Callbacks<String>>()
    private val closed = mutableListOf<String>()
    private val changes = mutableListOf<Boolean>()
    private var accepted = true
    private val proxy = A2dpProxy<String>(
        request = { registrations += it; accepted }, release = { closed += it },
    )

    @Test
    fun homeTimeoutDoesNotWakeOtherOwnersOrReplaceThePendingRegistration() {
        val deadlines = mutableListOf<Runnable>()
        var homeTimeouts = 0
        val home = HomeConnectionReads({ deadlines += it }, { deadlines -= it }, { homeTimeouts++ })
        fun observeHome() = home.observeProxyWait(proxy.snapshot.awaitingDelivery)
        proxy.attach { changes += it }
        proxy.bind()
        observeHome()
        val firstDeadline = deadlines.removeAt(0)
        firstDeadline.run()
        assertEquals(DeviceListStatus.PROXY_TIMED_OUT, home.listStatus(DeviceListStatus.WAITING_FOR_PROXY))
        assertEquals(1, homeTimeouts)
        assertTrue(changes.isEmpty())

        // Rechecking from Home or resuming a different lease can't restart the deadline or rebind.
        proxy.bind()
        observeHome()
        assertTrue(deadlines.isEmpty())
        proxy.detach()
        proxy.attach { changes += it; observeHome() }
        proxy.bind()
        val first = registrations.single()
        first.connected("first")
        assertEquals("first", proxy.snapshot.service)
        assertEquals(listOf(false), changes)

        first.disconnected()
        firstDeadline.run()
        assertEquals(DeviceListStatus.WAITING_FOR_PROXY, home.listStatus(DeviceListStatus.WAITING_FOR_PROXY))
        assertEquals(1, homeTimeouts)
        assertEquals(1, deadlines.size)

        proxy.detach()
        assertEquals(listOf("first"), closed)
        proxy.attach { changes += it; observeHome() }
        proxy.bind()
        registrations.last().connected("second")
        first.disconnected()
        assertEquals("second", proxy.snapshot.service)
        assertTrue(deadlines.isEmpty())
    }

    @Test
    fun rejectedRegistrationCanRetryAndAnUnownedLateDeliveryIsClosed() {
        proxy.attach { changes += it }
        accepted = false
        proxy.bind()
        assertFalse(proxy.snapshot.awaitingDelivery)
        accepted = true
        proxy.bind()
        assertTrue(proxy.snapshot.awaitingDelivery)
        proxy.detach()

        registrations.last().connected("late")
        assertEquals(listOf("late"), closed)
        assertNull(proxy.snapshot.service)
        assertTrue(changes.isEmpty())
    }
}
