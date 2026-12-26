// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.TimeUnit.MILLISECONDS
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
    fun restoresQualityAfterStablePartialAudioWithoutRequiringDirectReadinessOrTheOldCodec() {
        for (initial in listOf(before, aac44State, before.copy(specific = CodecSpecific(one = 1003)))) {
            val scenario = Scenario(initial)
            scenario.device.readyDirect = false
            scenario.onDispatch = { if (scenario.dispatches.size == 2) scenario.device.actual = balanced }
            val result = scenario.restore()

            assertEquals(RestoreEngine.Status.VERIFIED, result.status)
            assertEquals(balanced, result.actual)
            assertEquals(listOf(0L, 1_000L), scenario.dispatches)
            assertEquals(listOf(target, target), scenario.device.writes)
            assertEquals(1, scenario.claims)
            assertEquals(1_000L, scenario.elapsed)
        }
    }

    @Test
    fun stableQualityOnlyMissUsesLateOpportunityWithoutExtendingBudget() {
        val scenario = Scenario(partial)
        assertEquals(RestoreEngine.Status.DIFFERENT, scenario.restore().status)
        assertEquals(listOf(0L, 3_000L), scenario.dispatches)
        assertEquals(4_000L, scenario.elapsed)
        assertEquals(1, scenario.claims)
    }

    @Test
    fun multipleUnchangedFieldsStayingBeforeTheSwitchAndUnknownQualityOnlyObserve() {
        for (output in listOf(before, aac44State, partial.copy(specific = CodecSpecific(one = 9001)))) {
            val scenario = Scenario(if (output == aac44State) aac44State else before)
            scenario.onDispatch = { scenario.device.actual = output }
            assertEquals(RestoreEngine.Status.DIFFERENT, scenario.restore(target.copy(bitsPerSample = 2)).status)
            assertEquals(listOf(0L), scenario.dispatches)
            assertEquals(4_000L, scenario.elapsed)
        }
    }

    @Test
    fun persistentPartialOutputUsesAtMostThreeWritesAndReadsAtTheSharedDeadline() {
        val scenario = Scenario()
        assertEquals(RestoreEngine.Status.DIFFERENT, scenario.restore().status)
        assertEquals(listOf(0L, 1_000L, 3_000L), scenario.dispatches)
        assertEquals(4_000L, scenario.elapsed)
        assertEquals(listOf(0L, 1_000L), scenario.device.lastPending?.reads)
        assertEquals(1, scenario.claims)
    }

    @Test
    fun lateSuccessAndFreshPreWriteMatchAreConfirmedWithoutASetterOrExtraClaim() {
        val converged = Scenario()
        converged.onPreparation = { if (converged.preparations == 2) converged.device.actual = balanced }
        assertEquals(RestoreEngine.Status.VERIFIED, converged.restore().status)
        assertEquals(listOf(0L), converged.dispatches)
        assertEquals(1, converged.claims)

        val preWrite = Scenario()
        preWrite.onPreparation = { preWrite.device.actual = balanced }
        assertEquals(RestoreEngine.Status.VERIFIED, preWrite.restore().status)
        assertEquals(emptyList<Long>(), preWrite.dispatches)
        assertEquals(1, preWrite.claims)
    }

    @Test
    fun unavailableDirectReadAtTheOpportunityIsNotReplacedByAnEarlierReadOrReport() {
        val scenario = Scenario()
        scenario.device.clock.afterWait = {
            if (scenario.elapsed >= 1_000L) {
                scenario.device.actual = null
                if (scenario.elapsed == 1_000L) scenario.device.lastPending!!.report(partial)
            }
        }
        val result = scenario.restore()
        assertEquals(RestoreEngine.Status.DIFFERENT, result.status)
        assertEquals(partial, result.actual)
        assertEquals(listOf(0L), scenario.dispatches)
    }

    @Test
    fun preparationCannotDispatchLateOrUseAnUnsupportedInheritedCombination() {
        val delayed = Scenario()
        delayed.onPreparation = { if (delayed.preparations == 2) delayed.device.clock.now += MILLISECONDS.toNanos(600) }
        assertEquals(RestoreEngine.Status.DIFFERENT, delayed.restore().status)
        assertEquals(listOf(0L, 3_000L), delayed.dispatches)
        assertEquals(4_000L, delayed.elapsed)

        val unsupported = Scenario()
        unsupported.onPreparation = {
            if (unsupported.preparations == 2) unsupported.device.capabilities = listOf(
                CodecCapability(ldac, 2, 2, 2), CodecCapability(ldac, 8, 4, 2),
            )
        }
        val result = unsupported.restore()
        assertEquals(RestoreEngine.Status.DIFFERENT, result.status)
        assertEquals(partial, result.actual)
        assertEquals(listOf(0L), unsupported.dispatches)
        assertEquals(1_000L, unsupported.elapsed)
    }

    @Test
    fun unknownCorrectionCapabilityOrInheritedDepthCanConvergeWithinTheOriginalBudget() {
        for (missingRow in listOf(true, false)) {
            val scenario = Scenario()
            scenario.onPreparation = {
                if (scenario.preparations == 2) {
                    if (missingRow) scenario.device.capabilities = emptyList()
                    else scenario.device.actual = partial.copy(bitsPerSample = 0)
                }
            }
            scenario.device.clock.afterWait = {
                if (scenario.elapsed >= 2_000L) scenario.device.actual = balanced
            }
            assertEquals(RestoreEngine.Status.VERIFIED, scenario.restore().status)
            assertEquals(listOf(0L), scenario.dispatches)
            assertEquals(2_000L, scenario.elapsed)
        }
    }

    @Test
    fun unrelatedSetterBetweenWindowsDisqualifiesTheRemainingCorrections() {
        val scenario = Scenario()
        scenario.device.clock.afterWait = {
            if (scenario.elapsed == 500L)
                checkNotNull(scenario.device.reports.dispatch("A", 1, { scenario.device.clock.now })).close()
        }
        assertEquals(RestoreEngine.Status.CANCELLED, scenario.restore().status)
        assertEquals(listOf(0L), scenario.dispatches)
        assertEquals(1, scenario.preparations)
    }

    @Test
    fun aSecondSetterExceptionRetainsTheFirstObservationAndReportsTheError() {
        val scenario = Scenario()
        scenario.onDispatch = { if (scenario.dispatches.size == 2) error("response unavailable") }
        val result = scenario.restore()

        assertEquals(RestoreEngine.Status.DIFFERENT, result.status)
        assertEquals(RestoreEngine.Reason.VERIFICATION, result.reason)
        assertEquals(partial, result.actual)
        assertNotNull(result.stageError)
        assertEquals(2, scenario.device.writes.size)
        assertEquals(1, scenario.claims)
    }

    @Test
    fun correctionRechecksPersistedEligibilityWithoutAnotherClaim() {
        val scenario = Scenario()
        var revisionCurrent = true
        scenario.device.beforeAuthorization = { if (scenario.device.writes.isNotEmpty()) revisionCurrent = false }
        val result = scenario.restore(current = { revisionCurrent })
        assertEquals(RestoreEngine.Status.CANCELLED, result.status)
        assertEquals(1, scenario.claims)
        assertEquals(2, scenario.preparations)
        assertEquals(listOf(0L), scenario.dispatches)
    }

    private inner class Scenario(input: CodecState = before) {
        val device = FakeDevice(input).apply { capabilities = listOf(CodecCapability(ldac, 10, 6, 3)) }
        var claims = 0
            private set
        var preparations = 0
            private set
        var onPreparation: () -> Unit = {}
        var onDispatch: () -> Unit = {}
        val dispatches = mutableListOf<Long>()
        private val start = device.clock.now
        val elapsed get() = device.clock.millisSince(start)

        init {
            device.beforePreparation = { preparations++; onPreparation() }
            device.afterDispatch = {
                dispatches += elapsed
                device.actual = partial
                onDispatch()
            }
        }

        fun restore(
            request: CodecRequest = target, runtimeCurrent: () -> Boolean = { true }, current: () -> Boolean = runtimeCurrent,
        ) = RestoreEngine({}, device.clock.engine).restore(request, device, { ++claims == 1 },
            BooleanSupplier(runtimeCurrent), BooleanSupplier(current))
    }
}
