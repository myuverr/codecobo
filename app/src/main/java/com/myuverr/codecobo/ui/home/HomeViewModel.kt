// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.platform.ProfileFacts
import com.myuverr.codecobo.platform.VendorMode
import com.myuverr.codecobo.platform.VendorModeStore

internal class HomeViewModel(private val savedState: SavedStateHandle) : ViewModel() {
    var state by mutableStateOf(HomeState(draft = savedState[DraftKey] ?: EmptyDraft))
        private set

    private var editorRevision: Long? = null

    fun attachController() {
        // Revisions and in-flight operations belong to the Activity's controller instance.
        editorRevision = null
        if (state.screen?.probeInProgress == true) return
        val draft = if (state.screen?.savePending == true) EmptyDraft else state.draft
        publish(HomeState(draft = draft))
    }

    fun updateSources(
        screen: ScreenState, devicesKnown: Boolean, facts: ProfileFacts?,
        vendorModes: VendorModeStore.Facts? = null,
    ) {
        if (screen.probeInProgress) {
            val previous = state.screen?.takeIf { it.selectedAddress == screen.selectedAddress }
            val frozen = screen.copy(devices = previous?.devices ?: screen.devices, snapshot = previous?.snapshot,
                probeReport = previous?.probeReport ?: screen.probeReport)
            publish(state.copy(screen = frozen, facts = state.facts ?: facts,
                vendorModes = vendorModes ?: state.vendorModes))
            return
        }
        // An empty list before A2DP discovery is not a confirmed device change.
        val draft = if (devicesKnown) {
            val revision = screen.editorRevision
            val invalidated = editorRevision != null && editorRevision != revision
            editorRevision = revision
            state.draft.reconcile(screen, facts, invalidated)
        } else state.draft
        publish(HomeState(screen, facts, draft, vendorModes ?: state.vendorModes, state.vendorBusy))
    }

    /** Keeps a switch in its spinner until the earbuds report the state that was requested. */
    fun vendorBusy(mode: VendorMode, busy: Boolean) {
        val next = if (busy) state.vendorBusy + mode else state.vendorBusy - mode
        if (next != state.vendorBusy) publish(state.copy(vendorBusy = next))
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
        if (target.id.key == codecId?.key) this else copy(codecId = target.id)
    }

    fun selectParameter(selection: ParameterEdit) = edit { selection(state.parameters, this) }

    private fun edit(update: HomeEditor.() -> HomeEditor) {
        if (!state.canEditDraft) return
        val editor = state.editor.update()
        if (editor != state.editor) changeDraft(state.draft.copy(editor = editor, pendingSaved = null))
    }

    fun setRestore(enabled: Boolean) {
        if (state.busy || state.changingDevice) return
        val address = state.selectedAddress ?: return
        val savedEnabled = state.saved?.enabled == true
        val restore = if (enabled == savedEnabled) null else RestoreDraft(address, enabled)
        changeDraft(state.draft.copy(restore = restore))
    }

    fun submission(): HomeSubmission? {
        val editorState = state
        if (!editorState.canSubmit) return null
        val intent = editorState.submission ?: return HomeSubmission.Prepare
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

    private companion object {
        const val DraftKey = "draft"
        val EmptyDraft = HomeDraft()
    }
}

internal sealed interface EditSavedResult {
    data class OpenHome(val deviceToSelect: String?) : EditSavedResult
    data object Disconnected : EditSavedResult
    data object Ignored : EditSavedResult
}

internal sealed interface HomeSubmission {
    data object Prepare : HomeSubmission
    data class DisableRestore(val address: String) : HomeSubmission
    data class Submit(
        val request: CodecRequest,
        val intent: SubmissionIntent,
        val explicitLhdcEdit: Boolean = false,
        val probeSource: LhdcReportRevision? = null,
    ) : HomeSubmission
}
