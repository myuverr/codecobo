// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.FakeDevice
import com.myuverr.codecobo.core.ManualSubmission
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import com.myuverr.codecobo.core.aac44State
import com.myuverr.codecobo.core.aac48Request
import com.myuverr.codecobo.core.aac48State
import com.myuverr.codecobo.platform.BluetoothRepository.Snapshot
import com.myuverr.codecobo.platform.CodecWriteReports
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecControllerFinalReadbackTest {
    private val device = FakeDevice()
    private fun execute(intent: SubmissionIntent) =
        ManualSubmission(device.clock.engine).execute(device, aac48Request, intent) { true }

    @Test
    fun cachedBroadcastCanVerifyTheStageButCannotIndependentlyConfirmSubmission() {
        device.afterDispatch = {
            device.reports.report("A", 1, device.clock.now + 1, aac48State)
            device.actual = null
        }

        val result = execute(SubmissionIntent(true, SAVE_TARGET))
        assertEquals(ApplyEngine.Status.VERIFIED, result.outcome.status)
        assertEquals(listOf(aac48Request), device.writes)
        val cached = checkNotNull(device.reports.cached("A", 1))
        val output = checkNotNull(cached.currentOutput)
        assertEquals(CodecWriteReports.Age.CURRENT, cached.age)
        assertNull(Snapshot(output, device.capabilities).confirmFinalTarget(aac48Request))
        assertEquals(aac48Request, Snapshot(output, device.capabilities, direct = true).confirmFinalTarget(aac48Request))
    }

    @Test
    fun aDifferentFinalDirectReadCannotConfirmAPureSaveThatInitiallyMatched() {
        device.actual = aac48State
        val result = execute(SubmissionIntent(false, SAVE_TARGET))
        assertEquals(ManualSubmission.Path.ALREADY_MATCHED, result.path)
        assertNull(Snapshot(aac44State, device.capabilities, direct = true).confirmFinalTarget(aac48Request))
        assertTrue(device.writes.isEmpty())
    }
}
