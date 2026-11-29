// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.platform.ProfileFacts

internal data class HomeState(
    val screen: ScreenState? = null,
    val facts: ProfileFacts? = null,
    val draft: HomeDraft = HomeDraft(),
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
    private val selectedCapability = editor.capability(actual, capabilities)
    val selectedCodecId get() = selectedCapability?.id
    val selection get() = selectedCapability?.let { editor.selection(actual, it) }
    val rates get() = selectedCapability?.rates.orEmpty()
    val bits get() = selectedCapability?.bits.orEmpty()
    val channels get() = selectedCapability?.channels.orEmpty()
    val qualities get() = if (LdacQuality.supports(selectedCodecId)) LdacQuality.entries else emptyList()
    val busy get() = connection?.busy == true
    val selectedAddress get() = connection?.selectedAddress
    val selectedDevice get() = connection?.devices?.firstOrNull { it.address == selectedAddress }
    val canShowEditor get() = connection?.let { it.bluetoothPermission && it.devices.isNotEmpty() } == true
    val changingDevice get() = editor.deviceAddress != null && editor.deviceAddress != selectedAddress
    val canEditDraft get() = !changingDevice && connection?.canEdit == true
    private val restoreDraft get() = draft.restore?.takeIf { it.address == selectedAddress }?.enabled
    val restoreEnabled get() = restoreDraft ?: (saved?.enabled == true)
    val restorePending get() = restoreDraft != null && restoreDraft != (saved?.enabled == true)
    val request = if (draftAttached) editor.request(actual, capabilities) else null
    val submission = SubmissionIntent.choose(request, actual, saved,
        audioEdit = editor.hasAudioIntent, restoreEdit = restoreDraft)
    val canSubmit get() = !changingDevice && connection?.canPrepareEdit == true &&
        (submission != null || capabilities.isEmpty())

    private val draftAttached get() = !changingDevice && !savedDraftUnavailable
    private val selectedDeviceAvailable get() = connection?.let {
        it.bluetoothPermission && it.modeAvailable && selectedDevice != null
    } == true

    val savedTargetMatches get() = !restorePending && submission == null &&
        draftAttached && selectedDeviceAvailable && capabilities.isNotEmpty() && connection?.savePending != true &&
        saved?.request?.let { CodecRules.savedMatches(request, it) && CodecRules.matches(it, actual) } == true

    private fun matchesReceipt(receipt: SubmissionFeedback): Boolean {
        val target = request ?: return receipt.status != SubmissionFeedback.Status.RUNNING &&
            capabilities.isEmpty() && editor.codecId == null && editor.sampleRate == null
        // A completed explicit quality can still be shown after the draft resets to the observed output.
        val displayed = if (receipt.status != SubmissionFeedback.Status.RUNNING &&
            target.ldacQuality == null && target.id.key == actual?.id?.key
        ) target.copy(ldacQuality = LdacQuality.observe(actual)) else target
        return CodecRules.includes(displayed, receipt.request)
    }

    val currentSubmission get() = connection?.submissionFeedback?.takeIf {
        draftAttached && selectedDeviceAvailable && it.address == selectedAddress && matchesReceipt(it)
    }
    val completedTargetMatches get() = currentSubmission?.let { receipt ->
        !restorePending && connection?.savePending != true && submission == null &&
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
