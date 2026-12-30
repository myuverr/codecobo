// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.annotation.StringRes
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.HomeAssociation
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.platform.ProfileObservation

internal enum class SubmitFace { SUBMIT, APPLY_ONLY, SAVING, APPLIED, SAVED }

internal data class SubmitPresentation(
    val face: SubmitFace,
    @StringRes val label: Int = R.string.home_submit,
    @StringRes val status: Int? = null,
    val savedReceipt: SubmissionFeedback? = null,
)

private fun submitLabel(audioOnly: Boolean) = if (audioOnly) R.string.home_apply_once else R.string.home_submit

internal enum class AudioOptionsRead { READING, FAILED }

internal data class HomeReadRetry(val address: String, val audioOptions: Boolean, val profiles: Boolean)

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
    val parameters = editor.resolve(snapshot?.actual, capabilities, lastKnown = snapshot?.lastKnown == true,
        probeReport)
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
    val canEditDraft get() = !changingDevice && screen?.canEdit == true

    val readAddress get() = screen?.connectedSelection?.takeUnless { changingDevice }
    val audioOptionsRead: AudioOptionsRead?
        get() = if (readAddress != null && !hasAudioOptions && screen?.homeAssociation == HomeAssociation.ASSOCIATED) {
            if (screen.readingAudioOptions) AudioOptionsRead.READING else AudioOptionsRead.FAILED
        } else null
    val retryReads: HomeReadRetry?
        get() {
            val address = readAddress ?: return null
            val audioFailed = audioOptionsRead == AudioOptionsRead.FAILED && !busy
            val profilesFailed = profiles.readFailed
            return if (audioFailed || profilesFailed) HomeReadRetry(address, audioFailed, profilesFailed) else null
        }
    private val restoreDraft get() = draft.restore?.takeIf { it.address == selectedAddress }?.enabled
    val restoreEnabled get() = restoreDraft ?: (saved?.enabled == true)
    val restorePending get() = facts != null && restoreDraft != null && restoreDraft != (saved?.enabled == true)
    val request = if (draftAttached) parameters.request() else null
    val showsRestorePreference get() = facts != null && screen?.connectedSelection != null &&
        (request != null || saved?.enabled == true || restorePending || updatingRestorePreference)
    val canEditRestore get() = showsRestorePreference && !busy && !changingDevice
    val hasDeviceContent get() = snapshot != null || showsRestorePreference

    val submission = SubmissionIntent.choose(request, currentOutput, saved,
        targetIntent = parameters.targetIntent, restoreEdit = restoreDraft, targetLhdc = parameters.lhdcCodec)
        ?.let { if (facts == null && !it.saves) it.copy(scope = SubmissionIntent.Scope.AUDIO_ONLY) else it }
    val canSubmit get() = !changingDevice && !busy && screen?.connectedSelection != null &&
        submission?.let { !it.audioOnly || screen.homeAssociation == HomeAssociation.ASSOCIATED } == true
    val submitCommand: HomeSubmission?
        get() {
            if (!canSubmit) return null
            val address = checkNotNull(selectedAddress)
            val intent = checkNotNull(submission)
            return if (intent.applies || intent.saves) HomeSubmission.Submit(address, checkNotNull(request), intent)
            else HomeSubmission.DisableRestore(address)
        }
    val showsSubmit get() = hasAudioOptions || showsRestorePreference || submitPresentation.status != null

    private val draftAttached get() = !changingDevice && !savedDraftUnavailable
    private val selectedDeviceAvailable get() = screen?.connectedSelection != null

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
    private val updatingRestorePreference get() = screen?.restorePreferencePendingAddress?.let { it == selectedAddress } == true

    val submitPresentation: SubmitPresentation
        get() {
            val receipt = currentSubmission
            if (updatingRestorePreference || screen?.savePending == true && receipt?.status == SubmissionFeedback.Status.RUNNING) {
                return SubmitPresentation(SubmitFace.SAVING, submitLabel(receipt?.intent?.audioOnly == true), R.string.home_submitting)
            }
            if (!restorePending && submission == null && screen?.savePending != true) {
                if (receipt?.status == SubmissionFeedback.Status.APPLIED && CodecRules.matches(receipt.request, currentOutput)) {
                    return SubmitPresentation(SubmitFace.APPLIED, submitLabel(receipt.intent.audioOnly), R.string.home_completed_applied)
                }
                val stored = saved?.request
                if (stored != null && CodecRules.matches(stored, currentOutput)) {
                    if (receipt?.status == SubmissionFeedback.Status.SAVED && CodecRules.includes(stored, receipt.request)) {
                        return SubmitPresentation(SubmitFace.SAVED, status = R.string.home_completed_saved, savedReceipt = receipt)
                    }
                    if (draftAttached && hasAudioOptions && CodecRules.savedMatches(request, stored)) {
                        return SubmitPresentation(SubmitFace.SAVED, status = R.string.home_saved_unchanged)
                    }
                }
            }
            val audioOnly = submission?.audioOnly ?: (facts == null && !restoreEnabled)
            return SubmitPresentation(if (audioOnly) SubmitFace.APPLY_ONLY else SubmitFace.SUBMIT, submitLabel(audioOnly))
        }
}
