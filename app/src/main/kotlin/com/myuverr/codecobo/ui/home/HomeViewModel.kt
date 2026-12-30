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
        publish(HomeState(draft = state.recoveryDraft() ?: EmptyDraft))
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

    fun retryReads(address: String, reloadAudio: (String) -> Unit, retryProfiles: () -> Unit) {
        val retry = state.retryReads?.takeIf { it.address == address } ?: return
        if (retry.audioOptions) reloadAudio(address)
        if (retry.profiles) retryProfiles()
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

    fun submission(shown: HomeState = state): HomeSubmission? {
        val current = state
        if (shown.editor !== current.editor || shown.draft.restore != current.draft.restore ||
            shown.screen?.editorRevision != current.screen?.editorRevision) return null
        // Revalidate the displayed command without granting effects that appeared after rendering.
        return shown.submitCommand?.takeIf { it == current.submitCommand }
    }

    private fun changeDraft(draft: HomeDraft) = publish(state.copy(draft = draft))

    private fun publish(next: HomeState) {
        val previousCheckpoint = state.recoveryDraft()
        state = next
        val checkpoint = next.recoveryDraft()
        if (checkpoint != previousCheckpoint) savedState[DraftKey] = checkpoint
    }

    // The in-memory draft drives the UI; an interrupted operation starts from readback on recreation.
    private fun HomeState.recoveryDraft(): HomeDraft? {
        val checkpoint = if (screen?.savePending == true) HomeDraft(restore = draft.restore.takeIf {
            screen.submissionFeedback?.intent?.profile == SubmissionIntent.ProfileUpdate.NONE
        }) else draft
        return checkpoint.takeUnless { it == EmptyDraft }
    }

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
        val address: String,
        val request: CodecRequest,
        val intent: SubmissionIntent,
    ) : HomeSubmission
}
