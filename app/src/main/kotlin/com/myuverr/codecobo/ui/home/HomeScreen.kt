// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass.Companion.HEIGHT_DP_MEDIUM_LOWER_BOUND
import androidx.window.core.layout.WindowSizeClass.Companion.WIDTH_DP_EXPANDED_LOWER_BOUND
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.ui.theme.LocalAppTypeScale
import com.myuverr.codecobo.ui.theme.LocalPageSurface
import com.myuverr.codecobo.ui.theme.WindowTier
import com.myuverr.codecobo.ui.components.FloatingScrollContent
import com.myuverr.codecobo.ui.components.LocalFloatingNavigationClearance
import com.myuverr.codecobo.ui.components.PageTitle

/**
 * Two columns need more than an EXPANDED window: the pane is capped by the home max width and already
 * excludes system bars and cutouts, so a wide window can still leave too little room.
 */
internal fun showsWideHome(tier: WindowTier, paneWidth: Dp, paneHeight: Dp): Boolean =
    tier == WindowTier.EXPANDED &&
        paneWidth >= WIDTH_DP_EXPANDED_LOWER_BOUND.dp &&
        paneHeight >= HEIGHT_DP_MEDIUM_LOWER_BOUND.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScreen(
    state: HomeState,
    actions: HomeActions,
    active: Boolean,
    choosingDevice: Boolean,
    onChoosingDevice: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val snapshot = state.snapshot
    val names = remember(snapshot, resources, LocalConfiguration.current) {
        snapshot?.let { CodecNames.candidates(resources, it, state.codecIds) }.orEmpty()
    }
    val type = LocalAppTypeScale.current
    val navigationClearance = LocalFloatingNavigationClearance.current
    Surface(modifier.fillMaxSize(), color = LocalPageSurface.current.value) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            BoxWithConstraints(Modifier.widthIn(max = type.homeMaxWidth).fillMaxSize()) {
                val wide = showsWideHome(type.tier, maxWidth, maxHeight)
                Column {
                    TopAppBar(
                        title = { PageTitle(stringResource(R.string.app_name)) },
                        // The app shell already applies system-bar and cutout insets.
                        windowInsets = WindowInsets(0, 0, 0, 0),
                        // Keep the app bar on the animated page surface.
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = LocalPageSurface.current.value),
                    )
                    if (wide && snapshot != null && (state.hasAudioOptions || state.showsRestorePreference)) {
                        WideHomeEditor(state, Modifier.weight(1f), { onChoosingDevice(true) }, actions, names)
                    } else {
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                            val viewportHeight = (maxHeight - navigationClearance).coerceAtLeast(0.dp)
                            FloatingScrollContent(navigationClearance) {
                                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                    .padding(bottom = navigationClearance)) {
                                    if (state.hasConnectedDevices) {
                                        DeviceSelector(state, Modifier.padding(horizontal = type.gutter).padding(top = 7.dp)) {
                                            onChoosingDevice(true)
                                        }
                                        Spacer(Modifier.height(11.dp))
                                    }
                                    if (state.hasDeviceContent) {
                                        Column(Modifier.padding(horizontal = type.gutter)) {
                                            HomeReadout(state, actions, names)
                                            if (state.hasAudioOptions) Spacer(Modifier.height(3.dp))
                                            ParameterPane(state, actions, names)
                                        }
                                    } else {
                                        state.deviceNotice?.let { HomeEmptyState(it, state, actions, viewportHeight) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (choosingDevice && active) DevicePickerDialog(
        state,
        onDismiss = { onChoosingDevice(false) },
        onSelected = { address ->
            onChoosingDevice(false)
            actions.onDeviceSelected(address)
        },
        onOpenAccess = actions.onOpenDeviceAccess,
    )
}

@Composable
internal fun HomeReadout(state: HomeState, actions: HomeActions, names: Map<CodecId, String>) {
    state.snapshot?.let { ActualOutputCard(it) }
    PendingTarget(state, names)
    state.deviceNotice?.let { HomeInlineNotice(it, state, actions) }
}

/**
 * Target controls and restore preference shared by both layouts. Keying by device
 * restarts the selection animation instead of carrying it across a device switch.
 */
@Composable
internal fun ParameterPane(state: HomeState, actions: HomeActions, names: Map<CodecId, String>) {
    state.profileNotice?.let { HomeInlineNotice(it, state, actions) }
    if (state.hasAudioOptions) {
        key(state.selectedAddress, state.editor.deviceAddress) { TargetConfiguration(state, actions, names) }
        Spacer(Modifier.height(12.dp))
    }
    if (state.showsRestorePreference) {
        RestorePreference(state, actions.onRestoreChanged)
        Spacer(Modifier.height(12.dp))
    }
}
