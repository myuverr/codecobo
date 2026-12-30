// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertEquals
import org.junit.Test

class ConsentResultTest {
    @Test fun onlyBackingOutAndExplicitRejectionPauseAutomaticAssociation() {
        assertEquals(ConsentResult.ACCEPTED, ConsentResult.activityResult(-1))
        for (code in listOf(0, 1)) assertEquals(ConsentResult.CANCELLED, ConsentResult.activityResult(code))
        for (code in listOf(2, 3, 4, 17)) assertEquals(ConsentResult.FAILED, ConsentResult.activityResult(code))
    }

    @Test fun aLaunchedPromptUsesTheActivityResultInEitherDeliveryOrder() {
        for (cdmFirst in listOf(true, false)) {
            val outcomes = mutableListOf<ConsentResult>()
            val receipt = CompanionAssociations.PromptResult { result, _ -> outcomes += result }
            lateinit var activityResult: (ConsentResult) -> Unit
            receipt.launch { activityResult = it }

            if (cdmFirst) receipt.failedBeforeLaunch("canceled")
            activityResult(ConsentResult.activityResult(0))
            if (!cdmFirst) receipt.failedBeforeLaunch("canceled")

            assertEquals(listOf(ConsentResult.CANCELLED), outcomes)
        }
    }

    @Test fun serviceFailureBeforeLaunchingDoesNotWaitForAnActivityResult() {
        val outcomes = mutableListOf<Pair<ConsentResult, String>>()
        val receipt = CompanionAssociations.PromptResult { result, detail -> outcomes += result to detail }
        receipt.failedBeforeLaunch("Companion device service unavailable")

        assertEquals(listOf(ConsentResult.FAILED to "Companion device service unavailable"), outcomes)
    }
}
