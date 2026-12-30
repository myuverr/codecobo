// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.platform.ConsentResult

/** A changed Home input can request a check; the check's own results cannot. */
internal class HomeAssociationChecks(restoredConsentAddress: String? = null) {
    data class Target(val address: String, val shizuku: Boolean, val shizukuReady: Boolean)
    class Check(val target: Target, val consentResult: ConsentResult?) {
        @Volatile var dispatchAllowed = true
            private set

        fun revokeDispatch() { dispatchAllowed = false }
    }
    private class RestoredConsent(val address: String) {
        var result: ConsentResult? = null
    }

    var target: Target? = null
        private set
    private var pending = false
    private var running: Check? = null
    // Reserved on recreation, before either the navigation or result callback is available.
    private var restoredConsent = restoredConsentAddress?.let(::RestoredConsent)

    fun updateTarget(value: Target?): Boolean {
        if (target == value) return false
        target = value
        if (value == null || value.shizuku || value.address != restoredConsent?.address) restoredConsent = null
        pending = value != null
        revokeDispatch()
        running = null
        return true
    }

    fun revokeDispatch() { running?.revokeDispatch() }

    fun navigationHidden() {
        restoredConsent = null
        revokeDispatch()
    }

    fun leftForeground(showingConsent: Boolean) {
        revokeDispatch()
        // The confirmation we launched is not a new visit, regardless of receipt order.
        if (!showingConsent) requestCheck()
    }

    fun requestCheck() {
        pending = target != null
    }

    fun requestRetry(address: String, clearPause: (String) -> Unit) {
        val selected = target ?: return
        if (selected.address != address || (selected.shizuku && !selected.shizukuReady)) return
        // The explicit choice supersedes older consent even if a new check cannot start yet.
        clearPause(address)
        requestCheck()
    }

    fun acceptRealResult(forTarget: Target): Boolean {
        if (target !== forTarget) return false
        pending = false
        return true
    }

    fun restoredConsentReturned(address: String, result: ConsentResult) {
        val consent = restoredConsent?.takeIf { it.address == address } ?: return
        consent.result = result
        requestCheck()
    }

    fun start(): Check? {
        val value = target ?: return null
        if (!pending || running != null) return null
        pending = false
        val receipt = restoredConsent?.result
        restoredConsent = null
        return Check(value, receipt).also { running = it }
    }

    fun current(check: Check): Boolean = running === check

    fun finish(check: Check) {
        check.revokeDispatch()
        if (current(check)) running = null
    }
}
