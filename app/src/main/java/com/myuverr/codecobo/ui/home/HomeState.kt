// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.platform.ProfileFacts
import com.myuverr.codecobo.platform.VendorMode
import com.myuverr.codecobo.platform.VendorModeStore

internal data class HomeState(
    val screen: ScreenState? = null,
    val facts: ProfileFacts? = null,
    val draft: HomeDraft = HomeDraft(),
    val vendorModes: VendorModeStore.Facts? = null,
    val vendorBusy: Set<VendorMode> = emptySet(),
) {
    val connection get() = screen.takeIf { facts != null }
    val editor get() = draft.editor
    val saved get() = facts?.profile(selectedAddress)
    val restorePaused get() = facts?.paused == true
    val savedDraftUnavailable get() = capabilities.isNotEmpty() && draft.pendingSaved?.let { it.address == selectedAddress } == true

    val targetUnavailable get() = capabilities.isNotEmpty() && actual != null && request == null

    val snapshot get() = connection?.snapshot
    val actual get() = snapshot?.actual
    val capabilities get() = snapshot?.capabilities.orEmpty()
    val codecIds = capabilities.map { it.id }.distinctBy { it.key }
    val probeReport = connection?.probeReport?.takeIf { it.revision.address == selectedAddress }
    val parameters = editor.resolve(actual, capabilities, lastKnown = snapshot?.lastKnown == true, probeReport)
    val selectedCodecId get() = parameters.codecId
    val observedCodecId get() = actual?.id?.key.takeUnless { snapshot?.lastKnown == true }
    val busy get() = screen?.busy == true
    val canDiscoverProbe get() = !changingDevice && connection?.canDiscoverProbe(selectedAddress) == true
    val canOpenProbe get() = canDiscoverProbe && !busy
    val showProbeIntro get() = canDiscoverProbe && probeReport == null && connection?.probeIntroDismissed == false
    val selectedAddress get() = screen?.selectedAddress
    val devices get() = screen?.devices.orEmpty()
    val selectedDevice get() = devices.firstOrNull { it.address == selectedAddress }
    val hasConnectedDevices get() = screen?.bluetoothPermission == true && devices.isNotEmpty()
    val canShowEditor get() = hasConnectedDevices && facts != null
    val changingDevice get() = editor.deviceAddress != null && editor.deviceAddress != selectedAddress
    val canEditDraft get() = !changingDevice && connection?.canEdit == true
    val canChangeVendorMode get() = !busy && !changingDevice && selectedDevice != null
    fun vendorModeEnabled(mode: VendorMode): Boolean = vendorModes?.enabled(selectedAddress, mode) == true
    private val restoreDraft get() = draft.restore?.takeIf { it.address == selectedAddress }?.enabled
    val restoreEnabled get() = restoreDraft ?: (saved?.enabled == true)
    val restorePending get() = restoreDraft != null && restoreDraft != (saved?.enabled == true)
    val request = if (draftAttached) parameters.request() else null
    val submission = SubmissionIntent.choose(request, actual, saved,
        audioEdit = parameters.hasAudioIntent, restoreEdit = restoreDraft, targetLhdc = parameters.lhdcCodec)
    val canSubmit get() = !changingDevice && connection?.canPrepareEdit == true &&
        (submission != null || capabilities.isEmpty())

    private val draftAttached get() = !changingDevice && !savedDraftUnavailable
    private val selectedDeviceAvailable get() = connection?.let {
        it.bluetoothPermission && it.modeAvailable && selectedDevice != null
    } == true

    val savedTargetMatches get() = snapshot?.lastKnown != true && !restorePending && submission == null &&
        draftAttached && selectedDeviceAvailable && capabilities.isNotEmpty() && connection?.savePending != true &&
        saved?.request?.let { CodecRules.savedMatches(request, it) && CodecRules.matches(it, actual) } == true

    private fun matchesReceipt(receipt: SubmissionFeedback): Boolean {
        val target = request ?: return receipt.status != SubmissionFeedback.Status.RUNNING &&
            capabilities.isEmpty() && editor.codecId == null && editor.sampleRate == null
        return CodecRules.includes(target, receipt.request)
    }

    val currentSubmission get() = connection?.submissionFeedback?.takeIf {
        draftAttached && selectedDeviceAvailable && it.address == selectedAddress && matchesReceipt(it)
    }
    val configurationFailure get() = screen?.submissionFeedback?.takeIf {
        it.status == SubmissionFeedback.Status.NOT_ACHIEVED && it.address == selectedAddress && !changingDevice
    }
    val completedTargetMatches get() = currentSubmission?.let { receipt ->
        snapshot?.lastKnown != true && !restorePending && connection?.savePending != true && submission == null &&
            when (receipt.status) {
                SubmissionFeedback.Status.SAVED -> receipt.intent.saves && saved?.let {
                    it.address == receipt.address && CodecRules.includes(it.request, receipt.request) &&
                        CodecRules.matches(it.request, actual)
                } == true
                SubmissionFeedback.Status.APPLIED -> receipt.intent.applies && !receipt.intent.saves &&
                    CodecRules.matches(receipt.request, actual)
                else -> false
            }
    } == true
    val showCompletedPackage get() = savedTargetMatches || completedTargetMatches
    val submitting get() = connection?.savePending == true && currentSubmission?.status == SubmissionFeedback.Status.RUNNING
}
