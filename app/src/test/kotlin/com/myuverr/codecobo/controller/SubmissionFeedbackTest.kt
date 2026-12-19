// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import com.myuverr.codecobo.core.aac48Request
import org.junit.Assert.assertEquals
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

    private fun receipt(intent: SubmissionIntent) = SubmissionFeedback(
        1, "A1:B2:C3:D4:E5:F6", aac48Request, intent, SubmissionFeedback.Status.RUNNING,
    )
}
