// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.WriteArbiter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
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

        feed.begin("A", generation = 2, floor = 11).use { it.markDispatched(1) }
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
            pending.markDispatched(1)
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
        feed.begin("A", generation = 2, floor = 10).use { it.markDispatched(1) }
        feed.report("A", 2, 11, "post-write output")
        feed.observedDirect("A", 2, 9, 12, "query started with the old output")
        assertEquals("post-write output", feed.cached("A", 2)!!.currentOutput)
    }

    @Test
    fun aDirectObservationSupersedesAnOlderBroadcastWithoutRemovingWriteEvidence() {
        val feed = CodecWriteReports<String>()
        feed.begin("A", generation = 2, floor = 10).use { pending ->
            pending.markDispatched(1)
            feed.report("A", 2, 11, "negotiated output")
            feed.observedDirect("A", 2, 11, 12, "different current output")
            assertNull(feed.cached("A", 2)!!.currentOutput)
            assertEquals(listOf("negotiated output"), pending.drain().map { it.value })
        }
        feed.report("A", 2, 13, "newer report")
        assertEquals("newer report", feed.cached("A", 2)!!.currentOutput)
    }

    @Test
    fun followUpRequiresTheActualLastSetterEvenAfterItsWindowCloses() {
        val feed = CodecWriteReports<CodecState>()
        feed.begin("A", 2, 9).use { refused ->
            assertFalse(LdacFollowUp(LdacQuality.BALANCED, refused) { it }.start())
        }
        val followUp = watchDeadline(feed)
        assertTrue(followUp.prepare(6, partial) != null)
        // A different repository's setter would not leave a report in this repository.
        assertNull(followUp.prepare(7, partial))
        feed.forget("A")
        assertNull(followUp.prepare(6, partial))
    }

    @Test
    fun conflictBetweenTheDeadlineSampleAndWindowCloseCannotBeWashedAwayOrConfirmed() {
        val feed = CodecWriteReports<CodecState>()
        val first = feed.begin("A", 2, 10)
        first.markDispatched(6)
        val followUp = LdacFollowUp(LdacQuality.BALANCED, first) { it }
        assertTrue(followUp.start())
        feed.observedDirect("A", 2, 11, 12, partial)
        feed.report("A", 2, 13, partial.copy(specific = CodecSpecific(one = 9001)))
        first.close()
        feed.report("A", 2, 14, partial)
        assertNull(followUp.prepare(6, partial))
        feed.observedDirect("A", 2, 15, 16, matched)
        assertFalse(followUp.canConfirm(6, matched) { true })
    }

    @Test
    fun concurrentDirectConflictIsNotErasedByThePreparationRead() {
        val feed = CodecWriteReports<CodecState>()
        val followUp = watchDeadline(feed)
        val sampling = checkNotNull(followUp.prepare(6, partial))
        feed.observedDirect("A", 2, 15, 16, partial.copy(specific = CodecSpecific(one = 1002)))
        feed.observedDirect("A", 2, 14, 17, partial) { followUp.sampled(sampling, it) }
        assertFalse(followUp.canDispatch(6, partial))
    }

    @Test
    fun lateTargetCanBeConfirmedButObservingAResetPermanentlyDisqualifiesIt() {
        val feed = CodecWriteReports<CodecState>()
        val followUp = watchDeadline(feed)
        val sampling = checkNotNull(followUp.prepare(6, partial))
        feed.observedDirect("A", 2, 13, 14, matched) { followUp.sampled(sampling, it) }
        assertTrue(followUp.canConfirm(6, matched) { true })
        assertFalse(followUp.canConfirm(6, matched) { false })
        assertFalse(followUp.canDispatch(6, partial))
        feed.report("A", 2, 15, partial)
        feed.observedDirect("A", 2, 16, 17, matched)
        assertNull(followUp.prepare(6, partial))
        assertFalse(followUp.canConfirm(6, matched) { true })
    }

    @Test
    fun preparationCanInheritFreshPrivateWordsButCannotOverwriteAChangeAfterSampling() {
        val feed = CodecWriteReports<CodecState>()
        val followUp = watchDeadline(feed)
        val template = partial.copy(specific = CodecSpecific(two = 11, three = 22, four = 33))
        val sampling = checkNotNull(followUp.prepare(6, partial))
        feed.observedDirect("A", 2, 13, 14, template) { followUp.sampled(sampling, it) }
        assertTrue(followUp.canDispatch(6, template))
        assertFalse(followUp.canDispatch(6, partial))
        val second = feed.begin("A", 2, 15)
        feed.report("A", 2, 16, template)
        assertTrue(followUp.canDispatch(6, template))
        feed.report("A", 2, 17, template.copy(specific = template.specific.copy(four = 44)))
        feed.report("A", 2, 18, template)
        assertFalse(second.markFollowUpDispatched(7, { followUp.canDispatch(6, template) }) { true })
        assertFalse(second.watchFollowUp {}) // Refusal did not mark the second setter.
    }

    @Test
    fun aPrivateWordChangedBeforeThePreparationReadWasRegisteredRejectsItsOlderTemplate() {
        val feed = CodecWriteReports<CodecState>()
        val followUp = watchDeadline(feed)
        val sampling = checkNotNull(followUp.prepare(6, partial))
        feed.report("A", 2, 15, partial.copy(specific = CodecSpecific(three = 22)))
        feed.observedDirect("A", 2, 13, 14, partial) { followUp.sampled(sampling, it) }
        assertFalse(followUp.canDispatch(6, partial))
    }

    @Test
    fun revocationAfterAdmissionAndBeforeTheFinalMarkDoesNotAdvanceWriteFreshness() {
        val feed = CodecWriteReports<Long>()
        val arbiter = WriteArbiter()
        val automatic = checkNotNull(arbiter.automatic(arbiter.probeVersion()))
        assertTrue(automatic.beginAutomaticSetter())
        val second = feed.begin("A", 2, 10)
        feed.report("A", 2, 9, 0)
        val checkingEvidence = CountDownLatch(1)
        val release = CountDownLatch(1)
        val dispatched = AtomicReference<Boolean>()
        val writer = thread {
            try {
                dispatched.set(second.markFollowUpDispatched(7, {
                    checkingEvidence.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }, automatic::current))
            } finally {
                automatic.finishAutomaticSetter()
            }
        }
        try {
            assertTrue(checkingEvidence.await(5, TimeUnit.SECONDS))
            checkNotNull(arbiter.manual()).close()
        } finally {
            release.countDown()
            writer.join(5000)
        }
        assertEquals(false, dispatched.get())
        assertEquals(0L, feed.cached("A", 2)?.currentOutput)
        checkNotNull(arbiter.probe()).close()
    }

    private val partial = CodecState(CodecId.SONY_LDAC, 2, 4, 2)
    private val matched = partial.copy(specific = CodecSpecific(one = LdacQuality.BALANCED.code))

    private fun watchDeadline(feed: CodecWriteReports<CodecState>): LdacFollowUp<CodecState> =
        feed.begin("A", 2, 10).use { first ->
            first.markDispatched(6)
            LdacFollowUp(LdacQuality.BALANCED, first) { it }.also { followUp ->
                assertTrue(followUp.start())
                feed.observedDirect("A", 2, 11, 12, partial)
            }
        }

    @Test
    fun aConflictingObservationDuringPreparationCannotSupportTheFirstWriteEvidence() {
        val feed = CodecWriteReports<Long>()
        feed.report("A", 2, 9, 1003)
        assertTrue(feed.outputAgreesSince("A", 2, 10) { it == 0L })
        feed.observedDirect("A", 2, 11, 12, 0)
        assertTrue(feed.outputAgreesSince("A", 2, 10) { it == 0L })
        feed.report("A", 2, 13, 9001)
        assertFalse(feed.outputAgreesSince("A", 2, 10) { it == 0L })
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
