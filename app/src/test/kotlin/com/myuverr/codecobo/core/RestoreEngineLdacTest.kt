// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.function.BooleanSupplier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreEngineLdacTest {
    private val ldac = CodecId.SONY_LDAC
    private val before = CodecState(ldac, 8, 4, 2)
    private val partial = CodecState(ldac, 2, 4, 2)
    private val target = CodecRequest(ldac, 2, ldacPolicy = LdacQuality.BALANCED)
    private val balanced = partial.copy(specific = CodecSpecific(one = LdacQuality.BALANCED.code))

    @Test
    fun restoresQualityWhenTheJointWriteOnlyChangesTheRequestedAudio() {
        for (depth in listOf(4, 2)) {
            val scenario = Scenario()
            val request = target.copy(bitsPerSample = depth, channelMode = 2)
            val audio = partial.copy(bitsPerSample = depth)
            val complete = balanced.copy(bitsPerSample = depth)
            var first: ApplyEngine.Verification? = null
            scenario.device.afterDispatch = {
                if (scenario.device.writes.size == 1) {
                    scenario.device.actual = audio
                } else {
                    first = scenario.device.lastPending?.verification
                    scenario.device.actual = complete
                }
            }

            val result = scenario.restore(request)

            assertEquals(ApplyEngine.Status.DIFFERENT, first?.status)
            assertEquals(audio, first?.actual)
            assertEquals(listOf(request, request), scenario.device.writes)
            assertEquals(1, scenario.claims)
            assertEquals(3000L, scenario.elapsed)
            assertEquals(RestoreEngine.Status.VERIFIED, result.status)
            assertEquals(complete, result.actual)
        }
    }

    @Test
    fun explicitDepthOnlyChangeQualifiesAndTheFinalWritePinsTheNegotiatedStereo() {
        val scenario = Scenario(before.copy(sampleRate = 2))
        val depthTarget = target.copy(bitsPerSample = 2)
        val completedAudio = partial.copy(bitsPerSample = 2)
        scenario.device.afterDispatch = {
            scenario.device.actual = if (scenario.device.writes.size == 1) completedAudio
            else completedAudio.copy(specific = balanced.specific)
        }

        assertEquals(RestoreEngine.Status.VERIFIED, scenario.restore(depthTarget).status)
        assertEquals(listOf(depthTarget, depthTarget.copy(channelMode = 2)), scenario.device.writes)
        assertEquals(1, scenario.claims)
    }

    @Test
    fun onlyExplicitAudioChangesFromDefaultLdacCanContinue() {
        val cases = listOf(
            Triple("quality only", partial, target),
            Triple("channel only", partial.copy(channelMode = 1), target.copy(channelMode = 2)),
            Triple("unknown input rate", before.copy(sampleRate = 0), target),
            Triple("unknown input depth", partial.copy(bitsPerSample = 0), target.copy(bitsPerSample = 4)),
            Triple("entering LDAC", aac44State, target),
            Triple("unknown nonzero input policy", before.copy(specific = CodecSpecific(one = 9001)), target),
            Triple("adaptive is not default", before.copy(specific = CodecSpecific(one = 1003)), target),
            Triple("requested depth not reached", before, target.copy(bitsPerSample = 2)),
            Triple("requested channel not reached", before, target.copy(channelMode = 1)),
        )
        for ((label, input, request) in cases) {
            val scenario = Scenario(input)
            assertEquals(label, RestoreEngine.Status.DIFFERENT, scenario.restore(request).status)
            assertEquals(label, listOf(request), scenario.device.writes)
            assertEquals(label, 1, scenario.preparations)
        }
    }

    @Test
    fun readinessAndWritePreparationMustBothSupportTheDefaultLdacInput() {
        for ((readyDirect, beforeDirect, input) in listOf(
            Triple(false, true, before),
            Triple(true, false, before),
            Triple(true, true, partial),
            Triple(true, true, before.copy(specific = CodecSpecific(one = 9001))),
        )) {
            val scenario = Scenario()
            scenario.device.readyDirect = readyDirect
            scenario.device.prepareDirect = beforeDirect
            scenario.onPreparation = { scenario.device.actual = input }
            assertEquals(RestoreEngine.Status.DIFFERENT, scenario.restore().status)
            assertEquals(listOf(target), scenario.device.writes)
            assertEquals(1, scenario.preparations)
        }
    }

    @Test
    fun aMissingDeadlineQueryCannotBeReplacedWithAnEarlyReadOrABroadcast() {
        for (broadcast in listOf(false, true)) {
            val scenario = Scenario()
            scenario.device.clock.afterWait = {
                if (scenario.elapsed == 3000L) {
                    scenario.device.actual = null
                    if (broadcast) scenario.device.lastPending!!.report(partial)
                }
            }

            val result = scenario.restore()

            assertEquals(RestoreEngine.Status.DIFFERENT, result.status)
            assertEquals(partial, result.actual)
            assertEquals(if (broadcast) ApplyEngine.ObservationSource.CODEC_REPORT else ApplyEngine.ObservationSource.DIRECT_READ,
                scenario.device.lastPending?.verification?.source)
            assertEquals(1, scenario.preparations)
        }
    }

    @Test
    fun aConflictingReportOrANondefaultDeadlineNeverAuthorizesASecondStage() {
        for (observed in listOf(partial.copy(bitsPerSample = 2), partial.copy(specific = CodecSpecific(one = 9001)),
            partial.copy(specific = CodecSpecific(one = 1003)))
        ) {
            val scenario = Scenario()
            scenario.device.clock.afterWait = {
                if (scenario.elapsed == 3000L) scenario.device.lastPending!!.report(observed)
            }
            assertEquals(partial, scenario.restore().actual)
            assertEquals(1, scenario.preparations)
        }
        for (code in listOf(9001L, 1003L, 1002L)) {
            val scenario = Scenario()
            scenario.device.afterDispatch = { scenario.device.actual = partial.copy(specific = CodecSpecific(one = code)) }
            assertEquals(RestoreEngine.Status.DIFFERENT, scenario.restore().status)
            assertEquals(1, scenario.preparations)
        }
    }

    @Test
    fun alreadyVerifiedOrUnspecifiedQualityUsesOnlyTheOrdinaryWrite() {
        val successful = Scenario()
        successful.device.afterDispatch = { successful.device.actual = balanced }
        assertEquals(RestoreEngine.Status.VERIFIED, successful.restore().status)
        assertEquals(1, successful.preparations)
        assertEquals(0L, successful.elapsed)

        val ordinary = Scenario()
        assertEquals(RestoreEngine.Status.VERIFIED, ordinary.restore(target.copy(ldacPolicy = null)).status)
        assertEquals(1, ordinary.preparations)
    }

    @Test
    fun aManualSubmissionNeverEntersTheLdacContinuation() {
        val scenario = Scenario()
        val operation = scenario.device.operation({ true }) { error("unexpected disconnect") }
        val result = scenario.device.clock.engine.apply(operation, target, before) { true }

        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(listOf(target), scenario.device.writes)
        assertEquals(1, scenario.preparations)
    }

    @Test
    fun confirmsLateLdacConvergenceWithoutASecondSetterOrClaim() {
        val scenario = Scenario()
        var admissions = 0
        scenario.device.admitSetter = { ++admissions == 1 }
        scenario.device.clock.afterWait = {
            if (scenario.elapsed == 2900L) scenario.device.reports.report("A", 1, scenario.device.clock.now, partial)
        }
        scenario.onPreparation = { if (scenario.preparations == 2) scenario.device.actual = balanced }

        val result = scenario.restore()

        assertEquals(listOf(target), scenario.device.writes)
        assertEquals(ApplyEngine.Status.DIFFERENT, scenario.device.lastPending?.verification?.status)
        assertEquals(partial, scenario.device.lastPending?.verification?.actual)
        assertEquals(2, scenario.preparations)
        assertEquals(1, admissions)
        assertEquals(1, scenario.claims)
        assertEquals(RestoreEngine.Status.VERIFIED, result.status)
        assertEquals(balanced, result.actual)
        assertEquals(balanced, result.qualityObservation)
    }

    @Test
    fun lateMatchingReadDoesNotOverrideConflictingEvidenceOrAnotherSetter() {
        for (change in listOf("previous conflicting report", "overlapping default report", "interposed setter", "cached output")) {
            val scenario = Scenario()
            scenario.onPreparation = {
                if (scenario.preparations == 2) {
                    scenario.device.actual = balanced
                    if (change == "cached output") scenario.device.prepareDirect = false
                    if (change == "previous conflicting report") {
                        scenario.device.reports.report("A", 1, scenario.device.clock.now - 1,
                            partial.copy(specific = CodecSpecific(one = 1003)))
                    }
                }
            }
            scenario.device.beforeAuthorization = {
                if (scenario.preparations == 2) when (change) {
                    "overlapping default report" -> scenario.device.reports.report("A", 1, scenario.device.clock.now, partial)
                    "interposed setter" -> scenario.device.setterSequence++
                }
            }
            val result = scenario.restore()

            assertEquals(change, RestoreEngine.Status.DIFFERENT, result.status)
            assertEquals(change, partial, result.actual)
            assertEquals(change, listOf(target), scenario.device.writes)
            assertEquals(change, 1, scenario.claims)
        }
    }

    @Test
    fun aSkippedSecondPreparationDoesNotEraseTheFirstWriteOrItsReadback() {
        val replacements = listOf(partial.copy(bitsPerSample = 2), partial.copy(channelMode = 1),
            partial.copy(sampleRate = 8), balanced.copy(bitsPerSample = 2),
            partial.copy(specific = CodecSpecific(one = 9001)), null)
        for (actual in replacements) {
            val scenario = Scenario()
            scenario.onPreparation = { if (scenario.preparations == 2) scenario.device.actual = actual }
            val result = scenario.restore()

            assertEquals("second preparation at $actual", RestoreEngine.Status.DIFFERENT, result.status)
            assertEquals(RestoreEngine.Reason.VERIFICATION, result.reason)
            assertEquals(partial, result.actual)
            assertEquals(partial, result.qualityObservation)
            assertEquals(2, scenario.preparations)
            assertEquals(listOf(target), scenario.device.writes)
            assertEquals(1, scenario.claims)
        }
    }

    @Test
    fun stableDefaultOutputStillRequiresADirectReadAndOneSelectableRowAtPreparation() {
        for (direct in listOf(false, true)) {
            val scenario = Scenario()
            scenario.onPreparation = {
                if (scenario.preparations == 2) {
                    scenario.device.prepareDirect = direct
                    scenario.device.capabilities = if (direct) listOf(CodecCapability(ldac, 2, 2, 2), CodecCapability(ldac, 8, 4, 2))
                    else scenario.device.capabilities
                }
            }

            assertEquals(RestoreEngine.Status.DIFFERENT, scenario.restore().status)
            assertEquals(2, scenario.preparations)
            assertEquals(listOf(target), scenario.device.writes)
        }
    }

    @Test
    fun secondVerificationCanFailButThereIsNoThirdWrite() {
        for (secondOutput in listOf(partial, null)) {
            val scenario = Scenario()
            scenario.device.afterDispatch = {
                scenario.device.actual = if (scenario.device.writes.size == 1) partial else secondOutput
            }
            val result = scenario.restore()

            assertEquals(if (secondOutput == null) RestoreEngine.Status.UNVERIFIED else RestoreEngine.Status.DIFFERENT, result.status)
            assertEquals(RestoreEngine.Reason.VERIFICATION, result.reason)
            assertEquals(partial, result.actual)
            assertEquals(listOf(target, target.copy(bitsPerSample = 4, channelMode = 2)), scenario.device.writes)
            assertEquals(6000L, scenario.elapsed)
            assertEquals(1, scenario.claims)
        }
    }

    @Test
    fun aSecondSetterExceptionRetainsTheFirstObservationAndReportsTheError() {
        val scenario = Scenario()
        scenario.device.afterDispatch = {
            if (scenario.device.writes.size == 1) scenario.device.actual = partial else throw IllegalStateException("response unavailable")
        }
        val result = scenario.restore()

        assertEquals(RestoreEngine.Status.DIFFERENT, result.status)
        assertEquals(RestoreEngine.Reason.VERIFICATION, result.reason)
        assertEquals(partial, result.actual)
        assertNotNull(result.stageError)
        assertEquals(2, scenario.device.writes.size)
        assertEquals(1, scenario.claims)
    }

    @Test
    fun theSecondStageRechecksPersistedEligibilityAfterPreparationWithoutAnotherClaim() {
        for (fresh in listOf(partial, balanced)) {
            val scenario = Scenario()
            var revisionCurrent = true
            scenario.onPreparation = { if (scenario.preparations == 2) scenario.device.actual = fresh }
            scenario.device.beforeAuthorization = { if (scenario.device.writes.isNotEmpty()) revisionCurrent = false }
            val result = scenario.restore(current = { revisionCurrent })

            assertEquals(RestoreEngine.Status.CANCELLED, result.status)
            assertEquals(1, scenario.claims)
            assertEquals(2, scenario.preparations)
            assertEquals(listOf(target), scenario.device.writes)
        }
    }

    @Test
    fun manualPreemptionOrBatchRevocationAtAdmissionCannotDispatchTheSecondSetter() {
        for (manual in listOf(true, false)) {
            val scenario = Scenario()
            val arbiter = WriteArbiter()
            val queue = RestoreCodecQueue<Int>()
            val batch = queue.enqueue(1)
            val lease = checkNotNull(batch.acquire(arbiter, arbiter.probeVersion()))
            var replacement: WriteArbiter.Lease? = null
            scenario.device.admitSetter = {
                if (scenario.device.writes.size == 1) replacement = if (manual) arbiter.manual() else {
                    queue.cancel()
                    arbiter.probe()
                }
                batch.admitSetter(lease)
            }
            scenario.device.setterReturned = lease::finishAutomaticSetter
            val result = scenario.restore(runtimeCurrent = { lease.current() && !batch.cancelled })

            assertEquals(RestoreEngine.Status.CANCELLED, result.status)
            assertNotNull(replacement)
            assertEquals(1, scenario.claims)
            assertEquals(2, scenario.preparations)
            assertEquals(listOf(target), scenario.device.writes)
            batch.release(lease)
            assertTrue(replacement!!.current())
            replacement!!.close()
        }
    }

    private inner class Scenario(input: CodecState = before) {
        val device = FakeDevice(input).apply { capabilities = listOf(CodecCapability(ldac, 10, 6, 3)) }
        var claims = 0
            private set
        var preparations = 0
            private set
        var onPreparation: () -> Unit = {}
        private val start = device.clock.now
        val elapsed get() = device.clock.millisSince(start)

        init {
            device.beforePreparation = { preparations++; onPreparation() }
            device.afterDispatch = { device.actual = partial }
        }

        fun restore(
            request: CodecRequest = target, runtimeCurrent: () -> Boolean = { true }, current: () -> Boolean = runtimeCurrent,
        ) = RestoreEngine({}, device.clock.engine).restore(request, device, { ++claims == 1 },
            BooleanSupplier(runtimeCurrent), BooleanSupplier(current))
    }
}
