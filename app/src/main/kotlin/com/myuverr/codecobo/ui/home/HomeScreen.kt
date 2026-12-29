// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass.Companion.HEIGHT_DP_MEDIUM_LOWER_BOUND
import androidx.window.core.layout.WindowSizeClass.Companion.WIDTH_DP_EXPANDED_LOWER_BOUND
import com.myuverr.codecobo.ui.theme.adaptiveSp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.HomeAssociation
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
    val showEditor = state.canShowEditor
    val resources = LocalResources.current
    val snapshot = state.snapshot.takeIf { showEditor }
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
                    when {
                        showEditor && wide -> WideHomeEditor(
                            state, Modifier.weight(1f), { onChoosingDevice(true) }, actions, names,
                        )
                        showEditor -> Box(Modifier.weight(1f).fillMaxWidth()) {
                            FloatingScrollContent(navigationClearance) {
                                Column(
                                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                        .padding(horizontal = type.gutter).padding(top = 7.dp, bottom = navigationClearance),
                                ) {
                                    DeviceSelector(state) { onChoosingDevice(true) }
                                    Spacer(Modifier.height(11.dp))
                                    if (state.selectedDevice != null) ActualOutputCard(state)
                                    PendingTarget(state, names)
                                    if (state.capabilities.isNotEmpty()) Spacer(Modifier.height(3.dp))
                                    ParameterPane(state, actions, names)
                                }
                            }
                        }
                        else -> {
                            if (state.hasConnectedDevices) {
                                DeviceSelector(
                                    state, Modifier.padding(start = type.gutter, end = type.gutter, top = 7.dp),
                                ) { onChoosingDevice(true) }
                                DeviceAccessCard(state, actions, showUnavailable = false,
                                    modifier = Modifier.padding(horizontal = type.gutter).padding(top = 7.dp))
                            }
                            OfflineHome(state, Modifier.weight(1f), actions.onOpenBluetooth, actions.onOpenSettings)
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

/**
 * Target controls and the restore preference, shared by the scrolling page and the wide pane.
 * Keying by device restarts the selection animation instead of carrying it across a device switch.
 */
@Composable
internal fun ParameterPane(state: HomeState, actions: HomeActions, names: Map<CodecId, String>) {
    val hasOptions = state.capabilities.isNotEmpty()
    DeviceAccessCard(state, actions, showUnavailable = !hasOptions,
        modifier = Modifier.padding(bottom = if (hasOptions) 12.dp else 0.dp))
    if (hasOptions) key(state.selectedAddress, state.editor.deviceAddress) {
        TargetConfiguration(state, actions, names)
    }
    Spacer(Modifier.height(12.dp))
    if (state.selectedDevice != null) RestorePreference(state, actions.onRestoreChanged)
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun DeviceAccessCard(state: HomeState, actions: HomeActions, showUnavailable: Boolean, modifier: Modifier) {
    val screen = state.screen ?: return
    val address = screen.connectedSelection ?: return
    val heading = when (screen.homeAssociation) {
        HomeAssociation.REQUIRED -> R.string.home_association_required
        HomeAssociation.REQUESTING -> R.string.home_association_requesting
        HomeAssociation.PAUSED -> R.string.home_association_paused
        HomeAssociation.FAILED -> R.string.home_association_failed
        HomeAssociation.ASSOCIATED -> if (state.capabilities.isEmpty()) R.string.home_options_unavailable else return
        HomeAssociation.UNCHECKED -> if (showUnavailable) R.string.home_options_unavailable else return
    }
    val accessUnavailable = screen.shizukuRequested && !screen.shizukuReady
    val action = when (screen.homeAssociation) {
        HomeAssociation.REQUIRED -> if (accessUnavailable) R.string.home_permissions else R.string.home_associate
        HomeAssociation.PAUSED -> R.string.home_associate
        HomeAssociation.FAILED -> R.string.home_associate_retry
        HomeAssociation.ASSOCIATED -> R.string.home_options_reload
        else -> null
    }
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(heading), fontSize = 14.adaptiveSp, fontWeight = FontWeight.SemiBold)
            if (action != null) {
                val onClick: () -> Unit = when (action) {
                    R.string.home_permissions -> actions.onOpenDeviceAccess
                    R.string.home_options_reload -> { { actions.onReloadAudioOptions(address) } }
                    else -> { { actions.onAssociateDevice(address) } }
                }
                TextButton(onClick = onClick, enabled = !state.busy) { Text(stringResource(action)) }
            }
            if (accessUnavailable && screen.homeAssociation == HomeAssociation.PAUSED) {
                TextButton(onClick = actions.onOpenDeviceAccess) { Text(stringResource(R.string.home_permissions)) }
            }
        }
    }
}
