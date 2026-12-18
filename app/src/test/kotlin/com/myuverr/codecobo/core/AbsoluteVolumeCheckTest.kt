// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.ArrayDeque
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AbsoluteVolumeCheckTest {
    @Test fun `only verified routed addresses count regardless of connected count`() {
        val connected = setOf("A", "B")
        assertEquals(setOf("A"), confirmedA2dpOutputs(setOf("A"), connected))
        assertEquals(connected, confirmedA2dpOutputs(setOf("B", "A"), connected))
        assertNull(confirmedA2dpOutputs(setOf("A", null), connected))
        assertNull(confirmedA2dpOutputs(setOf("A", "C"), connected))
    }

    @Test fun `initial variable does not end the window or consume writes`() = runBlocking {
        val f = Fixture(VolumeBehavior.VARIABLE, VolumeBehavior.ABSOLUTE, VolumeBehavior.ABSOLUTE, VolumeBehavior.ABSOLUTE)
        val result = f.check()
        assertEquals(3, f.submissions.size)
        assertTrue(f.submissions.first() > 0)
        assertEquals(VolumeBehavior.VARIABLE, result.finalBehavior)
        assertFalse(result.applicationFailed)
    }

    @Test fun `repeated overrides exhaust the write budget but final is read only`() = runBlocking {
        val f = Fixture(defaultBehavior = VolumeBehavior.ABSOLUTE)
        val result = f.check()
        assertEquals(3, f.submissions.size)
        assertTrue(result.applicationFailed)
        assertEquals(VolumeBehavior.ABSOLUTE, result.finalBehavior)
        assertEquals(1_500L, f.reads.last())
    }

    @Test fun `a late worker skips elapsed write points`() = runBlocking {
        val f = Fixture(VolumeBehavior.VARIABLE, VolumeBehavior.ABSOLUTE, VolumeBehavior.ABSOLUTE)
        f.oversleep = 700
        f.check()
        assertEquals(listOf(1_200L), f.submissions)
        assertEquals(1_500L, f.reads.last())
    }

    @Test fun `absolute at final sample is not corrected even with unused write budget`() = runBlocking {
        val f = Fixture().apply { behaviorAtRead = { if (time == 1_500L) VolumeBehavior.ABSOLUTE else null } }
        val result = f.check()
        assertTrue(f.submissions.isEmpty())
        assertTrue(f.reads.any { it < 1_500L })
        assertEquals(VolumeBehavior.ABSOLUTE, result.finalBehavior)
    }

    @Test fun `final read is not attributed to an output set that just changed`() = runBlocking {
        val f = Fixture()
        f.afterRead = { if (f.time == 1_500L) f.outputs = emptySet() }
        val result = f.check()
        assertEquals("route_changed", result.reason)
        assertEquals(emptySet<String>(), result.changedOutputs)
        assertNull(result.finalBehavior)
        assertFalse(result.applicationFailed)
        assertTrue(f.submissions.isEmpty())
    }

    @Test fun `unknown behavior is not overwritten`() = runBlocking {
        val f = Fixture(defaultBehavior = VolumeBehavior.OTHER)
        val result = f.check()
        assertTrue(f.submissions.isEmpty())
        assertEquals(VolumeBehavior.OTHER, result.finalBehavior)
    }

    private class Fixture(vararg behavior: VolumeBehavior, private val defaultBehavior: VolumeBehavior = VolumeBehavior.VARIABLE) {
        private val observations = ArrayDeque(behavior.toList())
        val reads = mutableListOf<Long>()
        val submissions = mutableListOf<Long>()
        var time = 0L
        var oversleep = 0L
        var outputs = setOf("A")
        var afterRead: () -> Unit = {}
        var behaviorAtRead: () -> VolumeBehavior? = { null }

        suspend fun check() =
            AbsoluteVolumeCheck({ time }, { time += it + oversleep; oversleep = 0 })
                .run(setOf("A"), { true }, { outputs }, {
                    reads += time
                    afterRead()
                    behaviorAtRead() ?: observations.poll() ?: defaultBehavior
                }, {
                    submissions += time
                    AbsoluteVolumeCheck.Submission.Written
                })
    }
}
