// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.FakeDevice
import com.myuverr.codecobo.core.ManualSubmission
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import com.myuverr.codecobo.core.aac48Request
import com.myuverr.codecobo.core.aac48State
import com.myuverr.codecobo.core.aacCapabilities
import com.myuverr.codecobo.platform.BluetoothRepository
import com.myuverr.codecobo.platform.DiagnosticFields
import com.myuverr.codecobo.platform.diagnosticFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SubmissionFeedbackTest {
    @Test
    fun verifiedAndPersistedConfigurationIsReportedAsSaved() {
        assertEquals(SubmissionFeedback.Status.SAVED, receipt(SubmissionIntent(false, SAVE_TARGET)).completed(true, true, notAchieved = false).status)
        assertEquals(
            SubmissionFeedback.Status.SAVED,
            receipt(SubmissionIntent(true, SAVE_TARGET)).completed(true, true, notAchieved = false).status,
        )
    }

    @Test
    fun verifiedApplyWithoutSavingIsReportedAsApplied() {
        assertEquals(SubmissionFeedback.Status.APPLIED, receipt(SubmissionIntent(true)).completed(true, false, notAchieved = false).status)
    }

    @Test
    fun partialOrUnverifiedSubmissionDoesNotClaimCompletion() {
        val combined = receipt(SubmissionIntent(true, SAVE_TARGET))
        assertEquals(SubmissionFeedback.Status.FINISHED, combined.completed(true, false, notAchieved = false).status)
        assertEquals(SubmissionFeedback.Status.FINISHED, combined.completed(false, true, notAchieved = false).status)
        assertEquals(SubmissionFeedback.Status.FINISHED, combined.completed(false, false, notAchieved = false).status)
        assertEquals(SubmissionFeedback.Status.FINISHED, receipt(SubmissionIntent(true)).completed(false, false, notAchieved = false).status)
    }

    @Test
    fun anObservedMismatchIsNotGenericCompletion() {
        val result = receipt(SubmissionIntent(true, SAVE_TARGET)).completed(false, false, notAchieved = true)
        assertEquals(SubmissionFeedback.Status.NOT_ACHIEVED, result.status)
    }

    @Test
    fun verifiedApplicationAndUnconfirmedStorageRemainSeparateInTerminalEvidence() {
        val intent = SubmissionIntent(true, SAVE_TARGET)
        val device = FakeDevice().apply { clock.afterWait = { actual = aac48State } }
        val execution = ManualSubmission(device.clock.engine).execute(device, aac48Request, intent) { true }
        val readback = BluetoothRepository.Snapshot(checkNotNull(device.read()), aacCapabilities)
        val result = CodecController.SubmissionResult(
            execution.outcome, readback, CodecRules.confirmedRequest(aac48Request, readback.actual) != null,
            null, CodecController.ProfileCommit.UNCONFIRMED, "private storage failure details", false, null,
        )
        val encoded = diagnosticFields { result.finishedFacts(intent, this) }.encode()
        val evidence = DiagnosticFields.decode(encoded)
        assertEquals(listOf(aac48Request), device.writes)
        assertEquals("VERIFIED", evidence["status"])
        assertEquals(true, evidence["target_verified"])
        assertEquals("SAVE_TARGET", evidence["requested_profile_update"])
        assertEquals("UNCONFIRMED", evidence["profile_commit"])
        assertEquals(SubmissionFeedback.Status.FINISHED,
            receipt(intent).completed(result.verified, result.profileUpdated, result.notAchieved).status)
        assertFalse(encoded.contains("private storage failure details"))
    }

    private fun receipt(intent: SubmissionIntent) = SubmissionFeedback(
        1, "A1:B2:C3:D4:E5:F6", aac48Request, intent, SubmissionFeedback.Status.RUNNING,
    )
}
