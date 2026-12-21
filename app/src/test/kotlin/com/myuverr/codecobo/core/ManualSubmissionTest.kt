// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import com.myuverr.codecobo.platform.DiagnosticFields
import com.myuverr.codecobo.platform.diagnosticFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualSubmissionTest {
    private val device = FakeDevice()
    private val gate = OperationGate()
    private val token = gate.issue()

    private fun submit(
        intent: SubmissionIntent,
        afterWait: () -> Unit = {},
    ): ManualSubmission.Result {
        device.clock.afterWait = afterWait
        return ManualSubmission(device.clock.engine).execute(device, aac48Request, intent) { gate.isCurrent(token) }
    }

    @Test
    fun saveVerifiesActualOutputWithoutWritingBluetooth() {
        device.actual = aac48State

        val result = submit(SubmissionIntent(false, SAVE_TARGET))

        assertEquals(ApplyEngine.Status.VERIFIED, result.outcome.status)
        assertEquals(aac48State, result.outcome.actual)
        assertEquals("ALREADY_MATCHED", retained(result)["path"])
        assertEquals(0L, retained(result)["verification_stages"])
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun saveDoesNotApplyWhenActualOutputHasChanged() {
        val result = submit(SubmissionIntent(false, SAVE_TARGET))

        assertEquals(ApplyEngine.Status.DIFFERENT, result.outcome.status)
        assertEquals("SAVE_ONLY_OUTPUT_CHANGED", retained(result)["path"])
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun applyWaitsForMatchingReadback() {
        var waits = 0
        val result = submit(SubmissionIntent(true)) {
            if (++waits == 2) device.actual = aac48State
        }

        assertEquals(ApplyEngine.Status.VERIFIED, result.outcome.status)
        assertEquals(aac48State, result.outcome.actual)
        assertEquals("APPLY_ENGINE", retained(result)["path"])
        assertEquals(1L, retained(result)["verification_stages"])
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun skippedAacWriteReportsNoWriteWithoutLhdcAttribution() {
        val skipped = object : ApplyEngine.ReadableDevice by device {
            override fun write(request: CodecRequest): ApplyEngine.PendingWrite? = null
        }
        val result = ManualSubmission(device.clock.engine).execute(skipped, aac48Request, SubmissionIntent(true)) { true }

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.outcome.status)
        assertEquals("No codec write was sent", result.outcome.detail)
        val evidence = retained(result)
        assertEquals("NO_WRITE", evidence["issue"])
        assertEquals(0L, evidence["verification_stages"])
    }

    @Test
    fun aSkippedAacWriteIsCancellationWhenTheOperationWasInvalidated() {
        val skipped = object : ApplyEngine.ReadableDevice by device {
            override fun write(request: CodecRequest): ApplyEngine.PendingWrite? {
                gate.invalidate()
                return null
            }
        }
        val result = ManualSubmission(device.clock.engine).execute(skipped, aac48Request, SubmissionIntent(true)) {
            gate.isCurrent(token)
        }

        assertEquals(ApplyEngine.Status.CANCELLED, result.outcome.status)
        assertNull(result.outcome.issue)
        assertTrue(result.outcome.stages.isEmpty())
    }

    @Test
    fun mismatchedReadbackDoesNotClaimSuccessOrRewrite() {
        val result = submit(SubmissionIntent(true))

        assertEquals(ApplyEngine.Status.DIFFERENT, result.outcome.status)
        assertEquals(aac44State, result.outcome.actual)
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun missingReadbackIsNotVerification() {
        device.actual = null

        val result = submit(SubmissionIntent(true))

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.outcome.status)
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun expiredOperationDoesNotWrite() {
        gate.invalidate()

        val result = submit(SubmissionIntent(true))
        assertEquals(ApplyEngine.Status.CANCELLED, result.outcome.status)
        assertEquals("CANCELLED_BEFORE_APPLY", retained(result)["path"])
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun invalidationDuringReadbackStopsTheOperation() {
        val result = submit(SubmissionIntent(true)) { gate.invalidate() }

        assertEquals(ApplyEngine.Status.CANCELLED, result.outcome.status)
        assertEquals("CANCELLED", retained(result)["status"])
        assertEquals("APPLY_ENGINE", retained(result)["path"])
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun aMatchingApplyRequestIsNotAnApplyEngineWrite() {
        device.actual = aac48State

        val result = submit(SubmissionIntent(true, SAVE_TARGET))

        assertEquals(ApplyEngine.Status.VERIFIED, result.outcome.status)
        assertEquals("ALREADY_MATCHED", retained(result)["path"])
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun theStageThatFailedIsDistinctFromAnEarlierObservedOutput() {
        val id = CodecId.Extended(0x35053AFF)
        val request = CodecRequest(id, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 1))
        device.afterDispatch = {
            if (device.writes.size == 1) {
                device.actual = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x4000))
            } else {
                error("Private platform failure 00:11:22:33:44:55")
            }
        }
        val result = ManualSubmission(device.clock.engine).execute(device, request, SubmissionIntent(true)) { true }
        val evidence = retained(result)

        assertEquals(2, device.writes.size)
        assertEquals("APPLY_ENGINE", evidence["path"])
        assertEquals("UNVERIFIED", evidence["status"])
        assertEquals("CONTINUATION_EXCEPTION", evidence["issue"])
        assertEquals(1L, evidence["verification_stages"])
        assertEquals(0L, evidence["actual_lhdc_level"])
        assertEquals("unavailable", evidence["stage_output"])
        assertEquals("java.lang.IllegalStateException", evidence["exception"])
        assertFalse(evidence.values.any { it.toString().contains("00:11") })
    }

    private fun retained(result: ManualSubmission.Result) = DiagnosticFields.decode(
        diagnosticFields { manualExecution(result) }.encode(),
    )
}
