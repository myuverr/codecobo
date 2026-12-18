// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.ScreenState.OperationFailure
import com.myuverr.codecobo.core.AbsoluteVolumeWork
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.platform.AbsoluteVolumeControl
import com.myuverr.codecobo.platform.AbsoluteVolumeControl.Notice
import com.myuverr.codecobo.platform.ProfileObservation
import com.myuverr.codecobo.ui.components.LocalFloatingNavigationClearance
import com.myuverr.codecobo.ui.components.PageLayout
import com.myuverr.codecobo.ui.components.PageNote
import com.myuverr.codecobo.ui.library.*
import com.myuverr.codecobo.ui.management.ManagementData
import com.myuverr.codecobo.ui.preferences.rememberVolumePreferenceFeedback
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private const val ReconnectNoticeMillis = 5_000L

internal class LibraryPanel(
    private val context: Context,
    private val actions: Actions,
    private val profileFacts: StateFlow<ProfileObservation>,
) {
    interface Actions {
        fun enabled(address: String, enabled: Boolean)
        fun paused(paused: Boolean, complete: (OperationFailure) -> Unit)
        fun remove(address: String, revision: Long, complete: (OperationFailure) -> Unit)
    }

    private val volume by lazy { AbsoluteVolumeControl.get(context) }
    private var connection by mutableStateOf<ScreenState?>(null)
    private var devicesKnown by mutableStateOf(false)
    private var awaitingRestoreResult = false
    private var feedbackGeneration = 0L
    private var pageFeedback by mutableStateOf<PageFeedback?>(null)

    private sealed interface PageFeedback {
        data class Message(@StringRes val id: Int) : PageFeedback
        data class Reconnect(val notice: Notice.TurnedOff, val preferences: AbsoluteVolumeWork.Preferences) : PageFeedback
    }

    fun render(state: ScreenState, devicesKnown: Boolean) {
        if (awaitingRestoreResult && !state.busy) {
            showFailure(state.operationFailure)
            awaitingRestoreResult = false
        }
        connection = state
        this.devicesKnown = devicesKnown
    }

    fun showConnectionChanged() { pageFeedback = PageFeedback.Message(R.string.library_connection_changed) }

    fun clearFeedback() {
        awaitingRestoreResult = false
        feedbackGeneration++
        pageFeedback = null
    }

    @Composable
    fun Root(metadata: ManagementData, active: Boolean, onOpen: (DeviceKey) -> Unit) {
        val state = stateFor(metadata)
        val feedback = pageFeedback
        val message = when (feedback) {
            is PageFeedback.Reconnect -> {
                val route by volume.preferenceRoute.collectAsState()
                val current = feedback.notice.route === route && feedback.preferences === state.volume
                val accessibility = LocalAccessibilityManager.current
                LaunchedEffect(feedback, current) {
                    // Final removal can close the watcher before another route change can be observed.
                    if (current) delay(accessibility?.calculateRecommendedTimeoutMillis(
                        ReconnectNoticeMillis, containsText = true,
                    ) ?: ReconnectNoticeMillis)
                    if (pageFeedback === feedback) pageFeedback = null
                }
                R.string.volume_turned_off.takeIf { active && current }
            }
            is PageFeedback.Message -> feedback.id
            null -> null
        }
        WithFeedback(message) {
            LibraryScreen(
                state,
                onOpen = { device ->
                    clearFeedback()
                    onOpen(device)
                },
                onRestore = ::changeRestore,
                onPaused = { paused -> changeLocal { actions.paused(paused, it) } },
            )
        }
    }

    @Composable
    fun Details(
        device: DeviceKey,
        metadata: ManagementData,
        active: Boolean,
        onBack: () -> Unit,
        returnToLibrary: () -> Boolean,
        onOpenAccess: () -> Unit,
        onEdit: (String) -> Unit,
    ) {
        val state = stateFor(metadata)
        val detail = state.detail(device)
        // Callbacks can run before Compose has collected a committed write.
        fun currentState() = LibraryState(connection, metadata, profileFacts.value, volume.preferences.value, devicesKnown)

        // Capture the committed preferences with the notice, not later when navigation returns.
        var reconnectOnReturn by remember(device) { mutableStateOf<PageFeedback.Reconnect?>(null) }
        val volumeFeedback = rememberVolumePreferenceFeedback(detail?.key ?: device) { notice ->
            reconnectOnReturn = if (notice is Notice.TurnedOff && device.fromLibrary) {
                val latest = currentState()
                if (latest.hasSavedContent(device)) null else PageFeedback.Reconnect(notice, latest.volume)
            } else null
        }
        if (detail != null && active && reconnectOnReturn != null) SideEffect { reconnectOnReturn = null }
        LaunchedEffect(device, active, state.profiles, state.volume, state.connection?.submissionFeedback) {
            if (!active) return@LaunchedEffect
            val latest = currentState()
            if (latest.shouldReturnToLibrary(device)) {
                val reconnect = reconnectOnReturn
                reconnectOnReturn = null
                if (returnToLibrary() && reconnect != null && reconnect.notice === volumeFeedback.notice &&
                    reconnect.notice.route === volume.preferenceRoute.value && reconnect.preferences === latest.volume
                ) {
                    pageFeedback = reconnect
                }
            }
        }
        var deleting by remember(device) { mutableStateOf<DeviceProfile?>(null) }
        WithFeedback((pageFeedback as? PageFeedback.Message)?.id) {
            if (detail == null) {
                PageLayout(stringResource(R.string.home_nav_headphones), onBack = onBack) {
                    LibraryReadStatus(state)
                    AssociationReadStatus(state.associationStatus(device))
                }
            } else {
                DeviceDetailsScreen(
                    state, detail,
                    onBack = onBack,
                    onRestore = ::changeRestore,
                    onEdit = onEdit,
                    onDelete = { deleting = detail.saved },
                    onOpenAccess = onOpenAccess,
                    feedback = volumeFeedback,
                )
            }
        }
        deleting?.let { requested ->
            DeleteSheet(state, requested, onDismiss = { deleting = null }) {
                deleting = null
                changeLocal { actions.remove(requested.address, requested.revision, it) }
            }
        }
    }

    @Composable
    private fun stateFor(metadata: ManagementData): LibraryState {
        val preferences by volume.preferences.collectAsState()
        val profiles by profileFacts.collectAsState()
        LaunchedEffect(volume) { volume.refreshPreferences() }
        return LibraryState(connection, metadata, profiles, preferences, devicesKnown)
    }

    @Composable
    private fun WithFeedback(@StringRes message: Int?, content: @Composable () -> Unit) {
        val clearance = LocalFloatingNavigationClearance.current
        Column {
            Box(Modifier.weight(1f)) { content() }
            message?.let {
                PageNote(
                    stringResource(it),
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp + clearance)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun DeleteSheet(
        state: LibraryState,
        requested: DeviceProfile,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        val unchanged = state.profile(requested.address)?.revision == requested.revision
        val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
        val scope = rememberCoroutineScope()
        val colors = MaterialTheme.colorScheme
        ModalBottomSheet(sheetState = sheetState, onDismissRequest = onDismiss) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.library_delete_question), style = MaterialTheme.typography.titleLarge)
                if (state.profilesKnown && !unchanged) PageNote(stringResource(R.string.library_changed))
                Button(
                    onConfirm, Modifier.fillMaxWidth().testTag("confirm-delete"),
                    enabled = state.profilesKnown && unchanged && state.connection?.busy != true,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.error,
                        contentColor = colors.onError,
                    ),
                ) {
                    Icon(painterResource(R.drawable.ic_action_delete), null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.profile_delete))
                }
                TextButton({ scope.launch { sheetState.hide(); onDismiss() } }, Modifier.fillMaxWidth()) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        }
    }

    private fun changeRestore(address: String, enabled: Boolean) {
        if (connection?.busy == true) return
        clearFeedback()
        awaitingRestoreResult = true
        actions.enabled(address, enabled)
    }

    private inline fun changeLocal(action: ((OperationFailure) -> Unit) -> Unit) {
        if (connection?.busy == true) return
        clearFeedback()
        val generation = feedbackGeneration
        action { if (generation == feedbackGeneration) showFailure(it) }
    }

    private fun showFailure(failure: OperationFailure) {
        pageFeedback = when (failure) {
            OperationFailure.PROFILE_CHANGED -> PageFeedback.Message(R.string.library_changed)
            OperationFailure.PROFILE -> PageFeedback.Message(R.string.notice_profile_operation_failed)
            OperationFailure.RESTORE -> PageFeedback.Message(R.string.notice_profile_restore_failed)
            OperationFailure.NONE -> null
        }
    }
}
