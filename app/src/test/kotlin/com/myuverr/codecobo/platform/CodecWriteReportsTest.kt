// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecWriteReportsTest {
    @Test
    fun anOldBroadcastRemainsDisplayOnlyAfterAnotherOperationDispatchesASetter() {
        val feed = CodecWriteReports<String>()
        feed.report("A", 2, 9, "old output")
        feed.report("B", 2, 9, "other peer")
        assertEquals("old output", feed.cached("A", 2)!!.currentOutput)

        val refused = feed.begin("A", generation = 2, floor = 10)
        refused.close()
        assertEquals("old output", feed.cached("A", 2)!!.currentOutput)

        feed.begin("A", generation = 2, floor = 11).use { it.markDispatched() }
        val stale = feed.cached("A", 2)!!
        assertNull(stale.currentOutput)
        assertEquals("old output", stale.value)
        assertEquals("other peer", feed.cached("B", 2)!!.currentOutput)

        feed.report("A", 2, 12, "post-write output")
        assertEquals("post-write output", feed.cached("A", 2)!!.currentOutput)
        assertNull(feed.cached("A", 3)!!.currentOutput)
    }

    @Test
    fun anAgreeingDirectReadSuppliesItsPrivateBitsWithoutDiscardingTheBroadcastCandidates() {
        data class Status(val output: Int, val privateBits: Long, val candidates: List<Int>)
        val broadcast = Status(2, 0x10L, listOf(1, 2))
        val direct = Status(2, 0x100L, emptyList())
        val feed = CodecWriteReports<Status> { first, second -> first.output == second.output }
        feed.begin("A", generation = 2, floor = 10).use { pending ->
            pending.markDispatched()
            feed.report("A", 2, 11, broadcast)
            feed.observedDirect("A", 2, 11, 12, direct)
        }

        val cached = feed.cached("A", 2)!!
        assertEquals(CodecWriteReports.Age.CURRENT, cached.age)
        assertEquals(broadcast.candidates, cached.value.candidates)
        assertEquals(direct, cached.currentOutput)
    }

    @Test
    fun aReadAlreadyInFlightWhenTheSetterRanCannotSupersedeItsBroadcast() {
        val feed = CodecWriteReports<String>()
        feed.begin("A", generation = 2, floor = 10).use { it.markDispatched() }
        feed.report("A", 2, 11, "post-write output")
        feed.observedDirect("A", 2, 9, 12, "query started with the old output")
        assertEquals("post-write output", feed.cached("A", 2)!!.currentOutput)
    }

    @Test
    fun aDirectObservationSupersedesAnOlderBroadcastWithoutRemovingWriteEvidence() {
        val feed = CodecWriteReports<String>()
        feed.begin("A", generation = 2, floor = 10).use { pending ->
            pending.markDispatched()
            feed.report("A", 2, 11, "negotiated output")
            feed.observedDirect("A", 2, 11, 12, "different current output")
            assertNull(feed.cached("A", 2)!!.currentOutput)
            assertEquals(listOf("negotiated output"), pending.drain().map { it.value })
        }
        feed.report("A", 2, 13, "newer report")
        assertEquals("newer report", feed.cached("A", 2)!!.currentOutput)
    }

    @Test
    fun onlyReportsAfterTheWriteFloorForItsAddressAndGenerationCanWakeIt() {
        val feed = CodecWriteReports<String>()
        val pending = feed.begin("A", generation = 2, floor = 10)
        feed.report("B", 2, 11, "different address")
        feed.report("A", 1, 11, "previous connection")
        feed.report("A", 2, 10, "not after write")
        feed.report("A", 2, 11, "arrived during setter")

        // Interrupt first so an unintended condition wait fails instead of timing out.
        Thread.currentThread().interrupt()
        try {
            assertTrue(pending.awaitReport(1))
        } finally {
            Thread.interrupted()
        }
        assertEquals(listOf("arrived during setter"), pending.drain().map { it.value })
        assertTrue(pending.drain().isEmpty())
    }

    @Test
    fun equalValuesAreSeparateReceptionsAndAreNotReplayedIntoTheNextStage() {
        val feed = CodecWriteReports<String>()
        val first = feed.begin("A", generation = 2, floor = 10)
        feed.report("A", 2, 11, "same output")
        feed.report("A", 2, 12, "same output")

        assertEquals(listOf(11L, 12L), first.drain().map { it.receivedAt })
        assertTrue(first.drain().isEmpty())
        first.close()

        val next = feed.begin("A", generation = 2, floor = 13)
        assertTrue(next.drain().isEmpty())
        feed.report("A", 2, 14, "same output")
        assertEquals(listOf(14L), next.drain().map { it.receivedAt })
    }

    @Test
    fun reconnectOnTheSameAddressInvalidatesTheWindowAndDoesNotReplayItsReports() {
        val feed = CodecWriteReports<String>()
        val first = feed.begin("A", generation = 1, floor = 10)
        feed.report("A", 1, 11, "queued before disconnect")
        feed.invalidate()
        assertFalse(first.isCurrent())
        assertFalse(first.awaitReport(1))
        assertTrue(first.drain().isEmpty())

        val reconnected = feed.begin("A", generation = 2, floor = 12)
        first.close()
        feed.report("A", 1, 13, "old generation")
        feed.report("A", 2, 14, "current generation")
        assertTrue(reconnected.isCurrent())
        assertEquals(listOf("current generation"), reconnected.drain().map { it.value })
    }
}
