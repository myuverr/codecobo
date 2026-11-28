// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssociationFlowTest {
    private val host = FakeHost()
    private var current = true

    @Test
    fun continuesOnlyOnceAfterAssociationIsConfirmed() {
        AssociationFlow({ current }, host).start()
        host.inspections.single()(false)
        checkNotNull(host.association)()

        assertEquals(0, host.continued)
        val recheck = host.inspections.last()
        recheck(true)
        recheck(true)
        assertEquals(1, host.continued)
    }

    @Test
    fun failedAssociationRecheckDoesNotContinue() {
        AssociationFlow({ current }, host).start()
        host.inspections.single()(false)
        checkNotNull(host.association)()
        host.inspections.last()(false)

        assertTrue(host.failed)
        assertEquals(0, host.continued)
    }

    @Test
    fun anExistingAssociationNeedsNoConsent() {
        AssociationFlow({ current }, host).start()
        host.inspections.single()(true)

        assertEquals(null, host.association)
        assertEquals(1, host.continued)
    }

    @Test
    fun expiredAssociationCallbackDoesNotContinue() {
        AssociationFlow({ current }, host).start()
        host.inspections.single()(false)
        current = false
        checkNotNull(host.association)()

        assertEquals(1, host.inspections.size)
        assertEquals(0, host.continued)
    }

    private class FakeHost : AssociationFlow.Host {
        val inspections = mutableListOf<(Boolean) -> Unit>()
        var association: (() -> Unit)? = null
        var continued = 0
        var failed = false

        override fun inspect(result: (Boolean) -> Unit) { inspections += result }
        override fun associate(success: () -> Unit) { association = success }
        override fun authorized() { continued++ }
        override fun failed() { failed = true }
    }
}
