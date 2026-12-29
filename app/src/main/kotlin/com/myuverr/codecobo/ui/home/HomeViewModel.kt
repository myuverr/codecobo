// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback.Status
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.platform.ProfileFacts
import com.myuverr.codecobo.platform.ProfileObservation
import java.io.Serializable

internal class HomeViewModel(private val savedState: SavedStateHandle) : ViewModel() {
    var state by mutableStateOf(HomeState(draft = savedState[DraftKey] ?: EmptyDraft))
        private set

    // Keep the system prompt's identity across Activity recreation, without retaining its callbacks.
    data class LaunchedConsent(
        val requestCode: Int,
        val address: String,
        val pauseRevision: String? = null,
        val affectsHome: Boolean = false,
    ) : Serializable
    var launchedConsent: LaunchedConsent?
        get() = savedState[ConsentKey]
        set(value) { savedState[ConsentKey] = value }

    fun takeConsent(requestCode: Int): LaunchedConsent? {
        val consent = launchedConsent?.takeIf { it.requestCode == requestCode } ?: return null
        launchedConsent = null
        return consent
    }

    private data class SubmittedEditor(val transactionId: Long, val editor: HomeEditor)

    private var editorRevision: Long? = null
    private var submittedEditor: SubmittedEditor? = null

    fun attachController() {
        // Revisions and in-flight operations belong to the Activity's controller instance.
        editorRevision = null
        submittedEditor = null
        if (state.screen?.probeInProgress == true) return
        val draft = if (state.screen?.savePending == true) EmptyDraft else state.draft
        publish(HomeState(draft = draft))
    }

    fun updateSources(screen: ScreenState, profiles: ProfileObservation) {
        if (screen.probeInProgress) {
            val previous = state.screen?.takeIf { it.selectedAddress == screen.selectedAddress }
            val frozen = screen.copy(devices = previous?.devices ?: screen.devices, snapshot = previous?.snapshot,
                deviceListStatus = previous?.deviceListStatus ?: screen.deviceListStatus,
                probeReport = previous?.probeReport ?: screen.probeReport)
            publish(state.copy(screen = frozen, profiles = profiles))
            return
        }
        // An empty list before A2DP discovery is not a confirmed device change.
        val draft = if (screen.devicesKnown) {
            val revision = screen.editorRevision
            val invalidated = editorRevision != null && editorRevision != revision
            editorRevision = revision
            reconcileDraft(screen, profiles.facts, invalidated)
        } else state.draft
        publish(HomeState(screen, profiles, draft))
    }

    private fun reconcileDraft(screen: ScreenState, facts: ProfileFacts?, invalidated: Boolean): HomeDraft {
        val draft = state.draft.reconcile(screen, facts, invalidated)
        val submitted = submittedEditor ?: return draft
        // The immutable editor instance distinguishes a newer edit even when its values match.
        if (invalidated || !screen.bluetoothPermission || submitted.editor !== draft.editor) {
            submittedEditor = null
            return draft
        }
        val feedback = screen.submissionFeedback?.takeIf {
            it.id == submitted.transactionId && it.address == screen.selectedAddress
        } ?: return draft
        if (feedback.status == Status.RUNNING) return draft
        submittedEditor = null
        return when (feedback.status) {
            Status.APPLIED, Status.SAVED -> draft.copy(editor = HomeEditor(deviceAddress = screen.selectedAddress))
            else -> draft
        }
    }

    fun submissionAccepted(id: Long, editor: HomeEditor) {
        if (state.editor === editor) submittedEditor = SubmittedEditor(id, editor)
    }

    fun selectDevice(address: String): Boolean {
        val home = state
        if (!home.hasConnectedDevices || home.busy || address == home.selectedAddress ||
            home.devices.none { it.address == address }) {
            return false
        }
        changeDraft(HomeDraft(editor = HomeEditor(deviceAddress = address)))
        return true
    }

    fun editSaved(address: String): EditSavedResult {
        val screen = state.screen ?: return EditSavedResult.Ignored
        if (screen.busy) return EditSavedResult.Ignored
        val target = screen.devices.firstOrNull { it.address.equals(address, ignoreCase = true) }?.address
            ?: return EditSavedResult.Disconnected
        val facts = state.facts ?: return EditSavedResult.Ignored
        val pending = facts.profile(target)?.request?.let { SavedDraft(target, it) }
        val sameDevice = target == screen.selectedAddress
        val draft = if (sameDevice) {
            state.draft.copy(pendingSaved = pending).reconcile(screen, facts, editorInvalidated = false)
        } else HomeDraft(editor = HomeEditor(deviceAddress = target), pendingSaved = pending)
        changeDraft(draft)
        return EditSavedResult.OpenHome(deviceToSelect = target.takeUnless { sameDevice })
    }

    fun selectCodec(id: CodecId) = edit {
        val target = state.capabilities.firstOrNull { it.id.key == id.key } ?: return@edit this
        val switched = copy(codecId = target.id, implicitParameterCodec = null)
            .authorize(HomeEditor.Choice.CODEC, target.id.key != state.observedCodecId)
        if (target.lhdcBitrateCodec != null && lhdcLevel != null) switched.withLhdcLevel(lhdcLevel, target.id)
        else switched
    }

    fun selectParameter(selection: ParameterEdit) = edit {
        val selected = selection(state.parameters, this)
        if (selected == this || codecId != null) selected else selected.copy(
            implicitParameterCodec = if (selected.hasParameterEdits) {
                implicitParameterCodec ?: state.parameters.codecId?.key
            } else null,
        )
    }

    private fun edit(update: HomeEditor.() -> HomeEditor) {
        if (!state.canEditDraft) return
        val editor = state.editor.update()
        if (editor != state.editor) changeDraft(state.draft.copy(editor = editor, pendingSaved = null))
    }

    fun setRestore(enabled: Boolean) {
        if (!state.canEditRestore) return
        val address = checkNotNull(state.selectedAddress)
        val savedEnabled = state.saved?.enabled == true
        val restore = if (enabled == savedEnabled) null else RestoreDraft(address, enabled)
        changeDraft(state.draft.copy(restore = restore))
    }

    fun submission(): HomeSubmission? {
        val editorState = state
        if (!editorState.canSubmit) return null
        val intent = editorState.submission ?: return null
        return if (intent.applies || intent.saves) HomeSubmission.Submit(
            checkNotNull(editorState.request), intent, explicitLhdcEdit = editorState.parameters.lhdcLevel.hasEdit,
            probeSource = editorState.parameters.submissionProbeSource,
        ) else HomeSubmission.DisableRestore(checkNotNull(editorState.selectedAddress))
    }

    private fun changeDraft(draft: HomeDraft) = publish(state.copy(draft = draft))

    private fun publish(next: HomeState) {
        val previousCheckpoint = state.recoveryDraft()
        state = next
        val checkpoint = next.recoveryDraft()
        if (checkpoint != previousCheckpoint) savedState[DraftKey] = checkpoint
    }

    // The in-memory draft drives the UI; an interrupted operation starts from readback on recreation.
    private fun HomeState.recoveryDraft() = draft.takeUnless { it == EmptyDraft || screen?.savePending == true }

    companion object {
        // AndroidX restores the entire handle for this key. Bump it when the saved draft becomes incompatible.
        const val SavedDraftViewModelKey = "codecobo.home.v5"

        private const val ConsentKey = "home_launched_consent"
        private const val DraftKey = "draft"
        private val EmptyDraft = HomeDraft()
    }
}

internal sealed interface EditSavedResult {
    data class OpenHome(val deviceToSelect: String?) : EditSavedResult
    data object Disconnected : EditSavedResult
    data object Ignored : EditSavedResult
}

internal sealed interface HomeSubmission {
    data class DisableRestore(val address: String) : HomeSubmission
    data class Submit(
        val request: CodecRequest,
        val intent: SubmissionIntent,
        val explicitLhdcEdit: Boolean = false,
        val probeSource: LhdcReportRevision? = null,
    ) : HomeSubmission
}
