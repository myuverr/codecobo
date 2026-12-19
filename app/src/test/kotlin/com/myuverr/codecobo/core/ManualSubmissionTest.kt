// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualSubmissionTest {
    private val device = FakeDevice()
    private val gate = OperationGate()
    private val token = gate.issue()

    private fun submit(
        intent: SubmissionIntent,
        afterWait: () -> Unit = {},
    ): ApplyEngine.Result {
        device.clock.afterWait = afterWait
        return ManualSubmission(device.clock.engine).execute(device, aac48Request, intent) { gate.isCurrent(token) }
    }

    @Test
    fun saveVerifiesActualOutputWithoutWritingBluetooth() {
        device.actual = aac48State

        val result = submit(SubmissionIntent(false, SAVE_TARGET))

        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
        assertEquals(aac48State, result.actual)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun saveDoesNotApplyWhenActualOutputHasChanged() {
        val result = submit(SubmissionIntent(false, SAVE_TARGET))

        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun applyWaitsForMatchingReadback() {
        var waits = 0
        val result = submit(SubmissionIntent(true)) {
            if (++waits == 2) device.actual = aac48State
        }

        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
        assertEquals(aac48State, result.actual)
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun mismatchedReadbackDoesNotClaimSuccessOrRewrite() {
        val result = submit(SubmissionIntent(true))

        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(aac44State, result.actual)
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun missingReadbackIsNotVerification() {
        device.actual = null

        val result = submit(SubmissionIntent(true))

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun expiredOperationDoesNotWrite() {
        gate.invalidate()

        assertEquals(ApplyEngine.Status.CANCELLED, submit(SubmissionIntent(true)).status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun invalidationDuringReadbackStopsTheOperation() {
        val result = submit(SubmissionIntent(true)) { gate.invalidate() }

        assertEquals(ApplyEngine.Status.CANCELLED, result.status)
        assertEquals(listOf(aac48Request), device.writes)
    }
}
