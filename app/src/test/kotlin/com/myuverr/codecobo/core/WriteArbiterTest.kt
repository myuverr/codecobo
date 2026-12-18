// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WriteArbiterTest {
    @Test
    fun manualWorkKeepsOwnershipWhenPreemptedAutomaticWorkCloses() {
        val arbiter = WriteArbiter()
        val automatic = checkNotNull(arbiter.automatic(arbiter.probeVersion()))
        val manual = checkNotNull(arbiter.manual())

        assertFalse(automatic.current())
        assertTrue(manual.current())
        assertNull(arbiter.automatic(arbiter.probeVersion()))

        automatic.close()
        assertTrue(manual.current())
        assertNull(arbiter.automatic(arbiter.probeVersion()))

        manual.close()
        assertNotNull(arbiter.automatic(arbiter.probeVersion()))
    }

    @Test
    fun cancellingAutomaticWorkDoesNotCancelManualWork() {
        val arbiter = WriteArbiter()
        val manual = checkNotNull(arbiter.manual())

        arbiter.cancelAutomatic()

        assertTrue(manual.current())
        manual.close()
        val automatic = checkNotNull(arbiter.automatic(arbiter.probeVersion()))
        arbiter.cancelAutomatic()
        assertFalse(automatic.current())
    }
    @Test
    fun probeDoesNotPreemptAndCannotBePreemptedThroughRestoration() {
        val arbiter = WriteArbiter()
        val manual = checkNotNull(arbiter.manual())
        assertNull(arbiter.probe())
        manual.close()
        val queuedBeforeProbe = arbiter.probeVersion()
        val automatic = checkNotNull(arbiter.automatic(queuedBeforeProbe))
        assertNull(arbiter.probe())
        automatic.close()

        val probe = checkNotNull(arbiter.probe())
        val queuedDuringProbe = arbiter.probeVersion()
        assertNull(arbiter.probe())
        assertNull(arbiter.manual())
        assertNull(arbiter.automatic(queuedDuringProbe))
        arbiter.cancelAutomatic()
        assertTrue(probe.current())

        probe.close()
        assertNull(arbiter.automatic(queuedBeforeProbe))
        assertNull(arbiter.automatic(queuedDuringProbe))
        assertNotNull(arbiter.automatic(arbiter.probeVersion()))
    }
}
