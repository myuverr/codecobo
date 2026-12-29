// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import androidx.lifecycle.SavedStateHandle
import com.myuverr.codecobo.controller.HomeAssociationChecks.Target
import com.myuverr.codecobo.platform.ConsentResult
import com.myuverr.codecobo.ui.home.HomeViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeAssociationChecksTest {
    private val first = Target("AA:AA:AA:AA:AA:AA", shizuku = false, shizukuReady = false)
    private val second = first.copy(address = "BB:BB:BB:BB:BB:BB")

    @Test fun unchangedInputsAndOurOwnPromptDoNotRecheckButOrdinaryResumeDoes() {
        val checks = HomeAssociationChecks()
        assertNull(checks.start())
        checks.updateTarget(first)
        val check = checkNotNull(checks.start())
        checks.leftForeground(showingConsent = true)
        checks.finish(check)
        assertNull(checks.start())
        checks.updateTarget(first.copy())
        assertNull(checks.start())

        checks.leftForeground(showingConsent = false)
        assertEquals(first, checks.start()?.target)
    }

    @Test fun restoredHomeTimeoutIsDeliveredOnlyToTheInitialVisitEvenBeforeDeviceDiscovery() {
        val restored = HomeAssociationChecks(first.address)
        restored.restoredConsentReturned(first.address, ConsentResult.activityResult(2))
        restored.updateTarget(first)
        val check = checkNotNull(restored.start())
        assertEquals(ConsentResult.FAILED, check.consentResult)
        restored.finish(check)
        assertNull(restored.start())
        restored.requestCheck()
        assertNull(checkNotNull(restored.start()).consentResult)
    }

    @Test fun restoredLibraryFailureDoesNotSuppressALaterHomeVisitForTheSameDevice() {
        val home = HomeViewModel(SavedStateHandle())
        home.launchedConsent = HomeViewModel.LaunchedConsent(1001, first.address)
        val restored = HomeAssociationChecks(home.launchedConsent?.takeIf { it.affectsHome }?.address)
        val receipt = checkNotNull(home.takeConsent(1001))
        restored.restoredConsentReturned(receipt.address, ConsentResult.activityResult(2))
        restored.updateTarget(first)
        assertNull(checkNotNull(restored.start()).consentResult)
    }

    @Test fun leavingOrReselectingHomeDiscardsTheRestoredReceipt() {
        val hidden = HomeAssociationChecks(first.address)
        hidden.updateTarget(first)
        hidden.navigationHidden()
        hidden.restoredConsentReturned(first.address, ConsentResult.FAILED)
        // Revocation must work before the navigation observer has published the hidden target.
        assertNull(checkNotNull(hidden.start()).consentResult)

        val reselected = HomeAssociationChecks(first.address)
        reselected.updateTarget(first)
        reselected.restoredConsentReturned(first.address, ConsentResult.FAILED)
        reselected.updateTarget(second)
        reselected.updateTarget(first)
        assertNull(checkNotNull(reselected.start()).consentResult)
    }

    @Test fun staleChecksAndRealResultsCannotConsumeAnAtoBtoASelectionOrModeChange() {
        val checks = HomeAssociationChecks()
        checks.updateTarget(first)
        val stale = checkNotNull(checks.start())
        checks.updateTarget(second)
        assertEquals(second, checks.start()?.target)
        checks.updateTarget(first.copy())
        assertFalse(checks.acceptRealResult(stale.target))
        val next = checkNotNull(checks.start())
        checks.finish(stale)
        assertTrue(checks.current(next))

        val shizuku = first.copy(shizuku = true)
        checks.updateTarget(shizuku)
        assertFalse(checks.acceptRealResult(next.target))
        assertEquals(shizuku, checks.start()?.target)
        checks.updateTarget(null)
        assertNull(checks.start())
    }
}
