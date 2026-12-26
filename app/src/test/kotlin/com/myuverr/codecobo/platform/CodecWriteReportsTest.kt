// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecCorrection
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.DeviceProfile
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

        assertNull(feed.dispatch("A", 2, { 10 }) { false })
        assertEquals("old output", feed.cached("A", 2)!!.currentOutput)

        feed.dispatched("A", generation = 2, floor = 11).close()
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
        feed.dispatched("A", generation = 2, floor = 10).use {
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
        feed.dispatched("A", generation = 2, floor = 10).close()
        feed.report("A", 2, 11, "post-write output")
        feed.observedDirect("A", 2, 9, 12, "query started with the old output")
        assertEquals("post-write output", feed.cached("A", 2)!!.currentOutput)
    }

    @Test
    fun aDirectObservationSupersedesAnOlderBroadcastWithoutRemovingWriteEvidence() {
        val feed = CodecWriteReports<String>()
        feed.dispatched("A", generation = 2, floor = 10).use { pending ->
            feed.report("A", 2, 11, "negotiated output")
            feed.observedDirect("A", 2, 11, 12, "different current output")
            assertNull(feed.cached("A", 2)!!.currentOutput)
            assertEquals(listOf("negotiated output"), pending.drain().map { it.value })
        }
        feed.report("A", 2, 13, "newer report")
        assertEquals("newer report", feed.cached("A", 2)!!.currentOutput)
    }

    @Test
    fun conflictFromAnEarlierWindowIsNotErasedByFallBackToThePreviousOutput() {
        val feed = CodecWriteReports<CodecState>()
        val progress = CodecCorrection(target, initial)
        val first = feed.dispatched("A", 2, 0, progress::observed)
        feed.observedDirect("A", 2, 1, 2, partial)
        feed.observedDirect("A", 2, 1_000_000_000, 1_000_000_001, partial)
        assertTrue(first.whileCurrent { progress.prepare(partial, 1_000_000_001, false) } != null)

        val next = checkNotNull(feed.dispatch("A", 2, { 1_000_000_002 }, progress::observed,
            previous = first, onDispatch = progress::dispatched))
        first.close()
        val conflicting = partial.copy(specific = CodecSpecific(one = 9001))
        feed.report("A", 1, 1_000_000_001, conflicting)
        feed.observedDirect("A", 2, 2_000_000_000, 2_000_000_001, partial)
        feed.observedDirect("A", 2, 3_000_000_000, 3_000_000_001, partial)
        assertTrue(next.whileCurrent { progress.prepare(partial, 3_000_000_001, true) } != null)

        // Received during the first write; published only after the second window opened.
        feed.report("A", 2, 1_000_000_001, conflicting)
        assertTrue(next.drain().isEmpty())
        assertNull(next.whileCurrent { progress.prepare(partial, 3_000_000_001, true) })
    }

    @Test
    fun anOverlappingConflictCannotBeReusedAsNoWriteConfirmation() {
        val feed = CodecWriteReports<CodecState>()
        val progress = CodecCorrection(target, initial)
        val window = feed.dispatched("A", 2, 0, progress::observed)
        feed.observedDirect("A", 2, 1, 2, partial)
        feed.observedDirect("A", 2, 1_000_000_000, 1_000_000_001, partial)
        val proof = checkNotNull(window.whileCurrent { progress.prepare(partial, 1_000_000_001, false) })
        val matching = partial.copy(specific = CodecSpecific(one = LdacQuality.BALANCED.code))
        feed.report("A", 2, 1_000_000_003, partial.copy(specific = CodecSpecific(one = 9001)))
        feed.observedDirect("A", 2, 1_000_000_002, 1_000_000_004, matching) { progress.sampled(proof, it) }
        assertFalse(checkNotNull(window.whileCurrent { progress.admits(matching) }))
    }

    @Test
    fun changedPrivateWordsAfterSamplingRejectDispatchEvenIfTheyFallBack() {
        val feed = CodecWriteReports<CodecState>()
        val progress = CodecCorrection(target, initial)
        val first = feed.dispatched("A", 2, 0, progress::observed)
        feed.observedDirect("A", 2, 1, 2, partial)
        feed.observedDirect("A", 2, 1_000_000_000, 1_000_000_001, partial)
        val proof = checkNotNull(first.whileCurrent { progress.prepare(partial, 1_000_000_001, false) })
        val template = partial.copy(specific = CodecSpecific(two = 11, three = 22, four = 33))
        feed.observedDirect("A", 2, 1_000_000_002, 1_000_000_003, template) { progress.sampled(proof, it) }
        assertEquals(true, first.whileCurrent { progress.admits(template) })
        feed.report("A", 2, 1_000_000_004, template.copy(specific = CodecSpecific(two = 12, three = 22, four = 33)))
        feed.report("A", 2, 1_000_000_005, template)
        assertNull(feed.dispatch("A", 2, { 1_000_000_006 }) { first.whileCurrent { progress.admits(template) } == true })
        assertTrue(first.isCurrent())
    }

    @Test
    fun revocationBeforeFinalAdmissionDoesNotAdvanceWriteFreshness() {
        val feed = CodecWriteReports<Long>()
        val arbiter = WriteArbiter()
        val automatic = checkNotNull(arbiter.automatic(arbiter.probeVersion()))
        assertTrue(automatic.beginAutomaticSetter())
        feed.report("A", 2, 9, 0)
        val checkingEvidence = CountDownLatch(1)
        val release = CountDownLatch(1)
        val dispatched = AtomicReference<Boolean>()
        val writer = thread {
            try {
                dispatched.set(feed.dispatch("A", 2, { 10 }) {
                    checkingEvidence.countDown()
                    release.await(5, TimeUnit.SECONDS) && automatic.current()
                } != null)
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

    private val initial = CodecState(CodecId.SONY_LDAC, 8, 4, 2)
    private val partial = initial.copy(sampleRate = 2)
    private val target = CodecRequest(CodecId.SONY_LDAC, 2, ldacPolicy = LdacQuality.BALANCED)

    private fun <T : Any> CodecWriteReports<T>.dispatched(address: String, generation: Long, floor: Long,
        observe: ((T, Long, Boolean) -> Unit)? = null,
    ): CodecWriteReports<T>.Window = checkNotNull(dispatch(address, generation, { floor }, observe))

    @Test
    fun publishedRemovalOrReplacementRevokesCorrectionBetweenAuthorizationAndFinalAdmission() {
        val profile = DeviceProfile("A", "Headphones", "LDAC", target, enabled = true, revision = 1)
        for (profiles in listOf(emptyList(), listOf(profile.copy(revision = 2)))) {
            val feed = CodecWriteReports<CodecState>()
            val first = feed.dispatched("A", 2, 10)
            val facts = AtomicReference(ProfileFacts(listOf(profile), paused = false))
            val authorized = CountDownLatch(1)
            val published = CountDownLatch(1)
            val second = AtomicReference<CodecWriteReports<CodecState>.Window?>()
            val worker = thread {
                if (!facts.get().restoreCurrent("A", 1)) return@thread
                authorized.countDown()
                if (published.await(5, TimeUnit.SECONDS)) {
                    second.set(feed.dispatch("A", 2, { 12 }, previous = first) {
                        facts.get().restoreCurrent("A", 1)
                    })
                }
            }
            try {
                assertTrue(authorized.await(5, TimeUnit.SECONDS))
                facts.set(ProfileFacts(profiles, paused = false))
            } finally {
                published.countDown()
                worker.join(5000)
            }
            assertFalse(worker.isAlive)
            assertNull(second.get())
            assertTrue(first.isCurrent())
        }
    }

    @Test
    fun expiredCorrectionDoesNotReplaceThePreviousWindowAfterCheckingEligibility() {
        val feed = CodecWriteReports<String>()
        val previous = feed.dispatched("A", 1, 10)
        feed.report("A", 1, 11, "current output")
        var now = 12L
        assertNull(feed.dispatch("A", 1, { now }, cutoff = 13, previous = previous) {
            now = 14
            true
        })
        assertTrue(previous.isCurrent())
        assertEquals("current output", feed.cached("A", 1)?.currentOutput)
    }

    @Test
    fun templateChangeDuringPreparationRejectsTheOlderDirectSample() {
        val updates = listOf(partial.copy(bitsPerSample = 2), partial.copy(channelMode = 1),
            partial.copy(specific = CodecSpecific(three = 22)))
        for (newer in updates) {
            val feed = CodecWriteReports<CodecState>()
            val progress = CodecCorrection(target, initial)
            val first = feed.dispatched("A", 2, 0, progress::observed)
            feed.observedDirect("A", 2, 1, 2, partial)
            feed.observedDirect("A", 2, 1_000_000_000, 1_000_000_001, partial)
            val proof = checkNotNull(first.whileCurrent { progress.prepare(partial, 1_000_000_001, false) })
            feed.report("A", 2, 1_000_000_003, newer)
            feed.observedDirect("A", 2, 1_000_000_002, 1_000_000_004, partial) { progress.sampled(proof, it) }
            assertEquals("Newer template: $newer", false, first.whileCurrent { progress.admits(partial) })
        }
    }

    @Test
    fun aConflictingObservationDuringPreparationCannotSupportTheFirstWriteEvidence() {
        val feed = CodecWriteReports<Long>()
        feed.report("A", 2, 9, 1003)
        assertTrue(feed.recentOutputAgrees("A", 2, 10) { it == 0L })
        feed.observedDirect("A", 2, 11, 12, 0)
        assertTrue(feed.recentOutputAgrees("A", 2, 10) { it == 0L })
        feed.report("A", 2, 13, 9001)
        assertFalse(feed.recentOutputAgrees("A", 2, 10) { it == 0L })
    }

    @Test
    fun onlyReportsAfterTheWriteFloorForItsAddressAndGenerationCanWakeIt() {
        val feed = CodecWriteReports<String>()
        val pending = feed.dispatched("A", generation = 2, floor = 10)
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
        val first = feed.dispatched("A", generation = 2, floor = 10)
        feed.report("A", 2, 11, "same output")
        feed.report("A", 2, 12, "same output")

        assertEquals(listOf(11L, 12L), first.drain().map { it.receivedAt })
        assertTrue(first.drain().isEmpty())
        first.close()

        val next = feed.dispatched("A", generation = 2, floor = 13)
        assertTrue(next.drain().isEmpty())
        feed.report("A", 2, 14, "same output")
        assertEquals(listOf(14L), next.drain().map { it.receivedAt })
    }

    @Test
    fun reconnectOnTheSameAddressInvalidatesTheWindowAndDoesNotReplayItsReports() {
        val feed = CodecWriteReports<String>()
        val first = feed.dispatched("A", generation = 1, floor = 10)
        feed.report("A", 1, 11, "queued before disconnect")
        feed.invalidate()
        assertFalse(first.isCurrent())
        assertFalse(first.awaitReport(1))
        assertTrue(first.drain().isEmpty())

        val reconnected = feed.dispatched("A", generation = 2, floor = 12)
        first.close()
        feed.report("A", 1, 13, "old generation")
        feed.report("A", 2, 14, "current generation")
        assertTrue(reconnected.isCurrent())
        assertEquals(listOf("current generation"), reconnected.drain().map { it.value })
    }
}
