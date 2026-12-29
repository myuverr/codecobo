// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.platform.ProfileObservation

internal data class HomeState(
    val screen: ScreenState? = null,
    val profiles: ProfileObservation = ProfileObservation.Unread,
    val draft: HomeDraft = HomeDraft(),
) {
    val facts get() = profiles.facts
    val editor get() = draft.editor
    val saved get() = facts?.profile(selectedAddress)
    val restorePaused get() = facts?.paused == true
    val savedDraftUnavailable get() = hasAudioOptions && draft.pendingSaved?.let { it.address == selectedAddress } == true
    val targetUnavailable get() = hasAudioOptions && request == null

    val snapshot get() = screen?.snapshot?.takeIf { screen.connectedSelection != null }
    val currentOutput get() = snapshot?.takeUnless { it.lastKnown }?.actual
    val capabilities get() = snapshot?.capabilities.orEmpty()
    val codecIds = capabilities.map { it.id }.distinctBy { it.key }
    val probeReport = screen?.probeReport?.takeIf { facts != null && it.revision.address == selectedAddress }
    val parameters = editor.resolve(snapshot?.actual, capabilities, lastKnown = snapshot?.lastKnown == true, probeReport)
    val selectedCodecId get() = parameters.codecId
    val observedCodecId get() = currentOutput?.id?.key
    val busy get() = screen?.busy == true
    val canDiscoverProbe get() = facts != null && !changingDevice && screen?.canDiscoverProbe(selectedAddress) == true
    val canOpenProbe get() = canDiscoverProbe && !busy
    val showProbeIntro get() = canDiscoverProbe && probeReport == null && screen?.probeIntroDismissed == false
    val selectedAddress get() = screen?.selectedAddress
    val devices get() = screen?.devices.orEmpty()
    val selectedDevice get() = devices.firstOrNull { it.address == selectedAddress }
    val hasConnectedDevices get() = screen?.bluetoothPermission == true && devices.isNotEmpty()
    val hasAudioOptions get() = capabilities.isNotEmpty()
    val changingDevice get() = editor.deviceAddress != null && editor.deviceAddress != selectedAddress
    val canEditDraft get() = facts != null && !changingDevice && screen?.canEdit == true
    private val restoreDraft get() = draft.restore?.takeIf { it.address == selectedAddress }?.enabled
    val restoreEnabled get() = restoreDraft ?: (saved?.enabled == true)
    val restorePending get() = restoreDraft != null && restoreDraft != (saved?.enabled == true)
    val request = if (draftAttached) parameters.request() else null
    val showsRestorePreference get() = facts != null && screen?.connectedSelection != null &&
        (request != null || saved?.enabled == true || restorePending || updatingRestorePreference)
    val canEditRestore get() = showsRestorePreference && !busy && !changingDevice
    val hasDeviceContent get() = snapshot != null || showsRestorePreference

    val submission = if (facts != null) SubmissionIntent.choose(request, currentOutput, saved,
        targetIntent = parameters.targetIntent, restoreEdit = restoreDraft, targetLhdc = parameters.lhdcCodec) else null
    val canSubmit get() = !changingDevice && !busy && screen?.connectedSelection != null && submission != null
    val showsSubmit get() = hasAudioOptions || showsRestorePreference || submitting || showCompletedPackage

    private val draftAttached get() = !changingDevice && !savedDraftUnavailable
    private val selectedDeviceAvailable get() = facts != null && screen?.connectedSelection != null

    val savedTargetMatches get() = !restorePending && submission == null &&
        draftAttached && selectedDeviceAvailable && hasAudioOptions && screen?.savePending != true &&
        saved?.request?.let { CodecRules.savedMatches(request, it) && CodecRules.matches(it, currentOutput) } == true

    private fun matchesReceipt(receipt: SubmissionFeedback): Boolean {
        val target = request ?: return receipt.status != SubmissionFeedback.Status.RUNNING &&
            !hasAudioOptions && editor.codecId == null && editor.sampleRate == null
        return CodecRules.includes(target, receipt.request)
    }

    val currentSubmission get() = screen?.submissionFeedback?.takeIf {
        draftAttached && selectedDeviceAvailable && it.address == selectedAddress && matchesReceipt(it)
    }
    val configurationFailure get() = screen?.submissionFeedback?.takeIf {
        it.status == SubmissionFeedback.Status.NOT_ACHIEVED && it.address == selectedAddress && !changingDevice
    }
    val completedTargetMatches get() = currentSubmission?.let { receipt ->
        !restorePending && screen?.savePending != true && submission == null &&
            when (receipt.status) {
                SubmissionFeedback.Status.SAVED -> receipt.intent.saves && saved?.let {
                    it.address == receipt.address && CodecRules.includes(it.request, receipt.request) &&
                        CodecRules.matches(it.request, currentOutput)
                } == true
                SubmissionFeedback.Status.APPLIED -> receipt.intent.applies && !receipt.intent.saves &&
                    CodecRules.matches(receipt.request, currentOutput)
                else -> false
            }
    } == true
    val showCompletedPackage get() = savedTargetMatches || completedTargetMatches
    private val updatingRestorePreference get() = screen?.restorePreferencePendingAddress?.let { it == selectedAddress } == true
    val submitting get() = updatingRestorePreference ||
        screen?.savePending == true && currentSubmission?.status == SubmissionFeedback.Status.RUNNING
}
