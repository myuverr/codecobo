// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplyEngineTest {
    private val v5 = CodecId.Extended(0x4C35053AFF)
    private val v34 = CodecId.Extended(0x33053AFF)
    private val target = CodecRequest(v5, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6))

    private fun observed(word: Long, id: CodecId = v5) = CodecState(id, 2, 1, 2, CodecSpecific(one = word))

    @Test
    fun aMatchingDirectReadAfterTheSetterDoesNotWait() {
        val device = Simulated(aac44State) { aac48State }
        device.clock.afterWait = { error("A matched first read must not wait") }
        val result = apply(device, aac48Request)

        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
    }

    @Test
    fun aChangedReportDuringTheSetterCanVerifyWhenDirectReadIsUnavailable() {
        val device = Simulated(aac44State) { null }.apply {
            afterWrite = { it.report(aac48State) }
            clock.afterWait = { error("Buffered event must be visible before waiting") }
        }

        val result = apply(device, aac48Request)

        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
        assertEquals(setOf(aac48State), result.stages.single().observations)
        assertNull(result.stages.single().deadlineDirect)
    }

    @Test
    fun aSilentStageReportsItsOwnPreWriteStateSeparatelyFromPostWriteEvidence() {
        val beforeSetter = observed(0x8005)
        val device = Simulated(beforeSetter) { null }

        val result = device.clock.engine.apply(device, target, before = observed(0x8004)) { true }

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        val stage = result.stages.single()
        assertEquals(beforeSetter, stage.before)
        assertTrue(stage.observations.isEmpty())
        assertNull(stage.deadlineDirect)
    }

    @Test
    fun freshReportsWithThePreWriteValueArePostWriteEvidenceButDoNotProveAMiss() {
        val before = observed(0x8005)
        val device = Simulated(before) { null }.apply {
            afterWrite = {
                it.report(before)
                it.report(before)
            }
        }

        val result = apply(device)

        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        val stage = result.stages.single()
        assertEquals(before, result.actual)
        assertEquals(setOf(before), stage.observations)
        assertNull(stage.deadlineDirect)
    }

    @Test
    fun aConflictingBroadcastIsPositiveEvidenceButDoesNotReplaceTheDirectCurrentOutput() {
        val device = Simulated(aac44State) { aac44State }.apply {
            afterWrite = { it.report(aac48State) }
        }

        val result = apply(device, aac48Request)

        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(aac44State, result.actual)
        assertEquals(setOf(aac44State, aac48State), result.stages.single().observations)
        assertNull(result.stages.single().deadlineDirect)
        val evidence = requireNotNull(device.pending.verification)
        assertEquals(listOf(aac44State to ApplyEngine.ObservationSource.DIRECT_READ), device.pending.outputObservations)
        assertEquals(ApplyEngine.Status.DIFFERENT, evidence.status)
        assertEquals(4, evidence.reads)
        assertEquals(1, evidence.reports)
        assertEquals(2, evidence.distinct)
        assertEquals(1, evidence.outputObservations)
        assertEquals(3_000_000_000L, evidence.durationNanos)
    }

    @Test
    fun anEarlyDifferentReportDoesNotPreventLaterVerification() {
        val other = aac48State.copy(bitsPerSample = 2)
        val device = Simulated(aac44State) { aac44State }.apply {
            afterWrite = { it.report(other) }
            clock.afterWait = {
                if (clock.millisSince(pending.startedAtNanos) == 100L) {
                    reportDirect = aac48State
                    pending.report(aac48State)
                }
            }
        }

        val result = apply(device, aac48Request.copy(bitsPerSample = 1))

        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(0L, 100L), device.pending.reads)
        assertEquals(setOf(aac44State, other, aac48State), result.stages.single().observations)
        assertEquals(listOf(aac44State, aac48State), device.pending.outputObservations.map { it.first })
    }

    @Test
    fun offloadWithoutBroadcastsCanVerifyFromASparseDirectRead() {
        val device = Simulated(aac44State) { aac44State }.apply {
            clock.afterWait = { reportDirect = aac48State }
        }
        val result = apply(device, aac48Request)

        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(0L, 1_000L), device.pending.reads)
    }

    @Test
    fun aChangedDeadlineReadStillConflictsWithTheLatestReportAndKeepsTheDirectTag() {
        val before = observed(0x4000)
        val differentReport = observed(0x8003)
        val finallyObserved = observed(0x4005)
        val device = Simulated(before, sessionTag = 0x4000) { before }.apply {
            afterWrite = { it.report(differentReport) }
            clock.afterWait = {
                if (clock.millisSince(pending.startedAtNanos) == 600L) reportDirect = finallyObserved
            }
        }

        val result = device.clock.engine.apply(device, target, before, shortLhdcWindow = true) { true }

        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(finallyObserved, result.actual)
        assertEquals(setOf(before, differentReport, finallyObserved), result.stages.single().observations)
        assertNull(result.stages.single().deadlineDirect)
        assertEquals(0x4000L, device.sessionLhdcTag(v5))
    }

    @Test
    fun aNonConflictingDeadlineReadIsEvidenceEvenWhenItEqualsThePreWriteState() {
        val before = observed(0x4000)
        val device = Simulated(before) { before }

        val result = device.clock.engine.apply(device, target, before, shortLhdcWindow = true) { true }

        assertEquals(before, result.stages.single().deadlineDirect)
        assertEquals(listOf(0L, 200L, 400L, 600L), device.pending.reads)

        val crossGroup = Simulated(before.copy(sampleRate = 8)) { before }
        crossGroup.clock.engine.apply(crossGroup, target, before, shortLhdcWindow = true) { true }
        assertEquals(listOf(0L, 1_000L, 2_000L, 3_000L), crossGroup.pending.reads)
    }

    @Test
    fun anAgreeingLatestReportDoesNotBlockDeadlineDirectEvidence() {
        val before = observed(0x4000)
        val device = Simulated(before) { before }.apply {
            afterWrite = { it.report(observed(0x4003)) }
            clock.afterWait = {
                if (clock.millisSince(pending.startedAtNanos) == 100L) pending.report(before)
            }
        }

        val result = device.clock.engine.apply(device, target, before, shortLhdcWindow = true) { true }

        assertEquals(before, result.stages.single().deadlineDirect)
    }

    @Test
    fun rawUnknownLdacPolicyConflictsWithDirectDefaultEvenWhenBothPoliciesDecodeToNull() {
        val output = CodecState(CodecId.SONY_LDAC, 2, 4, 2)
        val request = CodecRequest(CodecId.SONY_LDAC, 2, ldacPolicy = LdacQuality.BALANCED)
        val device = Simulated(output) { output }.apply {
            afterWrite = { it.report(output.copy(specific = CodecSpecific(one = 9001))) }
        }

        val result = apply(device, request)

        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(output, result.actual)
        assertNull(result.stages.single().deadlineDirect)
    }

    @Test
    fun losingDirectReadAtDeadlineDoesNotReuseAnEarlierActualAsDeadlineEvidence() {
        val device = Simulated(aac44State) { aac44State }.apply {
            clock.afterWait = { reportDirect = null }
        }

        val result = apply(device, aac48Request)

        assertEquals(aac44State, result.actual)
        assertEquals(setOf(aac44State), result.stages.single().observations)
        assertNull(result.stages.single().deadlineDirect)
    }

    @Test
    fun activeTargetWithoutATagDoesNotRewriteEvenIfAudioParametersDiffer() {
        val device = Simulated(observed(0).copy(sampleRate = 8)) { error("No write expected") }

        val result = apply(device)

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(ApplyEngine.Issue.LHDC_TAG_UNAVAILABLE, result.issue)
        assertTrue(device.requests.isEmpty())
    }

    @Test
    fun oneOrdinarySwitchWithNoTagLeavesThePartialOutputUnverified() {
        val actual = observed(0)
        val device = Simulated(aac48State) { actual }

        val result = apply(device)
        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(actual, result.actual)
        assertEquals(listOf<Long?>(null), device.tags)
    }

    @Test
    fun sessionTagWinsOverTheSavedHintWhenTheActiveCodecDoesNotReportATag() {
        val device = Simulated(observed(0), sessionTag = 0x4000) { observed(0x4006) }
        val saved = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 5, 0x8000))

        assertEquals(ApplyEngine.Status.VERIFIED, apply(device, saved = saved).status)
        assertEquals(listOf(0x4000L), device.tags)
    }

    @Test
    fun aSavedHintForAnotherCodecIsNotUsed() {
        val device = Simulated(observed(0)) { error("No write expected") }
        val saved = target.copy(id = CodecId.Legacy(19), lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))

        assertEquals(ApplyEngine.Status.UNVERIFIED, apply(device, saved = saved).status)
        assertTrue(device.tags.isEmpty())
    }

    @Test
    fun learnsTagAfterSwitchAndRetainsPartialOutputWhenQualityIsRejected() {
        val actual = observed(0x4009)
        val device = Simulated(aac48State) { actual }
        val result = apply(device)
        assertEquals(listOf(null, 0x4000L), device.tags)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(actual, result.actual)
    }

    @Test
    fun recoversFromHistoricalTagWithoutProbing() {
        val device = Simulated(aac48State) { write ->
            when (write.lhdcQuality?.tag) {
                0x8000L -> aac48State
                0x4000L -> observed(0x4006)
                else -> observed(0x4009)
            }
        }
        val result = apply(device, saved = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 5, 0x8000)))
        assertEquals(listOf(0x8000L, null, 0x4000L), device.tags)
        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(0x8000L, null, 0x4000L), result.stages.map { it.submitted.lhdcQuality?.tag })
    }

    @Test
    fun adaptsToDifferentReadbackTagButNeverRewritesWithTheSameTag() {
        val device = Simulated(aac48State) { observed(0x4009) }
        val result = apply(device, target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000)))
        assertEquals(listOf(0x8000L, 0x4000L), device.tags)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
    }

    @Test
    fun currentTagWinsOverSessionAndSavedHints() {
        val active = Simulated(observed(0x4009), sessionTag = 0x8000) { observed(0x4006) }
        assertEquals(ApplyEngine.Status.VERIFIED,
            apply(active, saved = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))).status)
        assertEquals(listOf(0x4000L), active.tags)
    }

    @Test
    fun cancellationStopsBetweenWrites() {
        var current = true
        val cancelled = Simulated(aac48State) { current = false; observed(0x4009) }
        val result = apply(cancelled, current = { current })
        assertEquals(ApplyEngine.Status.CANCELLED, result.status)
        assertEquals(listOf<Long?>(null), cancelled.tags)
        assertTrue(result.stages.isEmpty())
        assertFalse(cancelled.pending.isCurrent())
    }

    @Test
    fun adaptiveSwitchNeedsNoSecondWriteWhenAlreadyAchieved() {
        val device = Simulated(aac48State) { observed(0x8009) }
        val adaptive = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 9))
        assertEquals(ApplyEngine.Status.VERIFIED, apply(device, adaptive).status)
        assertEquals(listOf<Long?>(null), device.tags)

        val v3 = Simulated(aac48State) { observed(0x8000, v34) }
        val zero = target.copy(id = v34, lhdcQuality = LhdcQuality(LhdcCodec.V34, 0))
        assertEquals(ApplyEngine.Status.VERIFIED, apply(v3, zero).status)
        assertEquals(listOf(0x8000L), v3.tags)
    }

    @Test
    fun theTagJustBeforeWritingTakesPrecedenceWithoutTriggeringAnExtraWrite() {
        val latest = observed(0x4009)
        val device = Simulated(aac48State, prepare = { it.withLhdcTag(latest) }) { latest }
        val historical = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))
        val result = apply(device, historical)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(listOf(0x4000L), device.tags)
    }

    @Test
    fun rejectsAnUnappliedLevelWithoutTryingAnotherTag() {
        val output = observed(0x8005)
        val device = Simulated(output) { output }
        val result = apply(device)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(output, result.actual)
        assertEquals(listOf(0x8000L), device.tags)
    }

    @Test
    fun missingQualityReadbackDoesNotHideTheEarlierSuccessfulSwitch() {
        val switched = observed(0x8009)
        val device = Simulated(aac48State) { request -> if (request.lhdcQuality == null) switched else null }
        val result = apply(device)
        assertEquals(listOf(null, 0x8000L), device.tags)
        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(switched, result.actual)
        assertNull(result.stageOutput)
        assertFalse(result.continuationFailed)
        val (bootstrap, quality) = result.stages
        assertNull(bootstrap.submitted.lhdcQuality)
        assertEquals(setOf(switched), bootstrap.observations)
        assertEquals(6, quality.submitted.lhdcQuality?.level)
        assertTrue(quality.observations.isEmpty())
        assertNull(quality.deadlineDirect)
    }

    @Test
    fun aSkippedQualityWriteReportsOnlyTheUnsentStageAfterTheSwitch() {
        val switched = observed(0x4009)
        val device = Simulated(aac48State, submit = { it.takeIf { request -> request.lhdcQuality == null } }) { switched }

        val result = apply(device)

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(ApplyEngine.Issue.NO_WRITE, result.issue)
        assertEquals(listOf(null, 0x4000L), device.requests.map { it.lhdcQuality?.tag })
        assertEquals(switched, result.actual)
        assertNull(result.stageOutput)
        assertNull(result.stages.single().submitted.lhdcQuality)
        assertEquals(setOf(switched), result.stages.single().observations)
        assertEquals("The follow-up LHDC quality write was not sent", result.detail)
    }

    @Test
    fun aSkippedTagCorrectionDoesNotClaimTheFirstQualityWriteWasUnsent() {
        val reported = observed(0x8009)
        val device = Simulated(observed(0x4009), submit = { it.takeIf { request -> request.lhdcQuality?.tag == 0x4000L } }) {
            reported
        }

        val result = apply(device)

        assertEquals(ApplyEngine.Issue.NO_WRITE, result.issue)
        assertEquals(listOf(0x4000L, 0x8000L), device.requests.map { it.lhdcQuality?.tag })
        assertEquals(0x4000L, result.stages.single().submitted.lhdcQuality?.tag)
        assertEquals(reported, result.actual)
        assertEquals("The follow-up LHDC quality write was not sent", result.detail)
    }

    @Test
    fun aThrownContinuationPreservesTheOrdinaryCallerStatusAndDetail() {
        val switched = observed(0x4009)
        val failure = SecurityException("setter denied")
        val device = Simulated(aac48State) { request ->
            if (request.lhdcQuality == null) switched else throw failure
        }

        val result = apply(device)

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(switched, result.actual)
        assertEquals(failure.toString(), result.detail)
        assertTrue(result.continuationFailed)
        assertEquals(ApplyEngine.Issue.CONTINUATION_EXCEPTION, result.issue)
        assertEquals(failure, result.stageError)
        assertNull(result.stageOutput)
    }

    @Test
    fun aBroadcastBootstrapTagStillLetsTheNextQualityWriteProceedAfterSilence() {
        val switched = observed(0x8009)
        val device = Simulated(aac48State) { null }.apply {
            afterWrite = { if (it.submitted.lhdcQuality == null) it.report(switched) }
        }

        val first = apply(device)
        assertEquals(ApplyEngine.Status.UNVERIFIED, first.status)
        assertEquals(setOf(switched), first.stages.first().observations)
        assertTrue(first.stages.last().observations.isEmpty())
        assertNull(device.read())
        assertEquals(0x8000L, device.sessionLhdcTag(v5))

        val next = apply(device, target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 7)))

        assertEquals(listOf(null, 0x8000L, 0x8000L), device.tags)
        val stage = next.stages.single()
        assertEquals(7, stage.submitted.lhdcQuality?.level)
        assertTrue(stage.observations.isEmpty())
        assertNull(stage.deadlineDirect)
    }

    @Test
    fun aTagTheStackCannotEncodeFailsWithoutAnOrdinarySwitchFallback() {
        val device = Simulated(observed(0), sessionTag = 0x4000, submit = { null }) {
            error("A failed tag write must not fall back to the ordinary switch")
        }

        val result = apply(device)

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(1, device.requests.size)
        assertTrue(device.tags.isEmpty())
    }

    @Test
    fun earlierOutputKeepsItsTimestampWhenFinalReadFails() {
        val device = Simulated(aac44State) { aac44State }
        val error = IllegalStateException("not exported")
        device.clock.afterWait = {
            if (device.clock.millisSince(device.pending.startedAtNanos) == 3000L) device.readError = error
        }
        val result = apply(device, aac48Request)
        val evidence = requireNotNull(device.pending.verification)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(ApplyEngine.DirectRead.FAILED, evidence.lastDirectRead)
        assertEquals(error, evidence.lastReadFailure)
        assertEquals(2_000_000_000L, evidence.outputOffsetNanos)
    }

    private fun apply(
        device: Simulated,
        request: CodecRequest = target,
        saved: CodecRequest? = null,
        current: () -> Boolean = { true },
    ) = device.clock.engine.apply(device, request, device.read(), saved, current = current)

    private class Simulated(
        initial: CodecState,
        val prepare: (CodecRequest) -> CodecRequest = { it },
        sessionTag: Long? = null,
        val submit: (CodecRequest) -> CodecRequest? = { it },
        val negotiate: (CodecRequest) -> CodecState?,
    ) : ApplyEngine.Device {
        private var sessionTag: Long? = sessionTag
        var reportDirect: CodecState? = initial
        val clock = VerificationClock()
        lateinit var pending: TestPendingWrite
        var afterWrite: (TestPendingWrite) -> Unit = {}
        val tags = mutableListOf<Long?>()
        val requests = mutableListOf<CodecRequest>()
        var readError: Exception? = null
        fun read(): CodecState? {
            readError?.let { throw it }
            return reportDirect
        }
        override fun connected() = true
        override fun sessionLhdcTag(id: CodecId) = sessionTag
        override fun write(request: CodecRequest): ApplyEngine.PendingWrite? {
            requests += request
            val submitted = submit(prepare(request)) ?: return null
            tags += submitted.lhdcQuality?.tag
            pending = TestPendingWrite(submitted, reportDirect, clock, ::read)
            reportDirect = negotiate(submitted)
            afterWrite(pending)
            return object : ApplyEngine.PendingWrite by pending {
                override fun rememberBroadcastTag(actual: CodecState) {
                    actual.v5Tag?.let { sessionTag = it }
                }
            }
        }
    }
}
