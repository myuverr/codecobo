// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class A2dpProxyTest {
    private val registrations = mutableListOf<A2dpProxy.Callbacks<String>>()
    private val timeouts = mutableListOf<Runnable>()
    private val closed = mutableListOf<String>()
    private val changes = mutableListOf<Boolean>()
    private var accepted = true
    private val proxy = A2dpProxy<String>(
        request = { registrations += it; accepted }, release = { closed += it },
        schedule = { timeouts += it }, cancel = { timeouts -= it },
    )

    @Test
    fun timeoutAndRadioRestartReuseTheRegistrationAcrossOwners() {
        proxy.attach { changes += it }
        proxy.bind()
        assertEquals(A2dpProxy.Wait.WAITING, proxy.snapshot.wait)
        timeouts.removeAt(0).run()
        assertEquals(A2dpProxy.Wait.RESTART_REQUIRED, proxy.snapshot.wait)
        assertEquals(listOf(false), changes)

        proxy.detach()
        proxy.attach { changes += it }
        proxy.bind()
        assertEquals(A2dpProxy.Wait.RESTART_REQUIRED, proxy.snapshot.wait)
        proxy.bind(radioRestarted = true)
        assertEquals(A2dpProxy.Wait.WAITING, proxy.snapshot.wait)
        val first = registrations.single()
        val restartedDeadline = timeouts.single()
        first.connected("first")
        assertEquals(emptyList<Runnable>(), timeouts)
        restartedDeadline.run()
        assertEquals("first", proxy.snapshot.service)
        assertEquals(A2dpProxy.Wait.IDLE, proxy.snapshot.wait)

        proxy.detach()
        assertEquals(listOf("first"), closed)
        proxy.attach { changes += it }
        proxy.bind()
        registrations.last().connected("second")
        first.disconnected()
        assertEquals("second", proxy.snapshot.service)
    }

    @Test
    fun rejectedRegistrationCanRetryAndAnUnownedLateDeliveryIsClosed() {
        proxy.attach { changes += it }
        accepted = false
        proxy.bind()
        assertEquals(A2dpProxy.Wait.IDLE, proxy.snapshot.wait)
        assertEquals(emptyList<Runnable>(), timeouts)
        accepted = true
        proxy.bind()
        proxy.detach()

        registrations.last().connected("late")
        assertEquals(listOf("late"), closed)
        assertNull(proxy.snapshot.service)
        assertEquals(emptyList<Boolean>(), changes)
    }
}
