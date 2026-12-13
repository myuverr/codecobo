// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.ui.theme.LocalWorkbenchColors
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
    var choosingDevice by rememberSaveable { mutableStateOf(false) }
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
                            state, Modifier.weight(1f), { choosingDevice = true }, actions, names,
                        )
                        showEditor -> Box(Modifier.weight(1f).fillMaxWidth()) {
                            FloatingScrollContent(navigationClearance) {
                                Column(
                                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                        .padding(horizontal = type.gutter).padding(top = 7.dp, bottom = navigationClearance),
                                ) {
                                    DeviceSelector(state) { choosingDevice = true }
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
                                ) { choosingDevice = true }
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
        onDismiss = { choosingDevice = false },
        onSelected = { address ->
            choosingDevice = false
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
    if (state.capabilities.isEmpty()) ReadPreparation(actions.onOpenSettings)
    else key(state.selectedAddress, state.editor.deviceAddress) {
        TargetConfiguration(state, actions, names)
    }
    Spacer(Modifier.height(12.dp))
    if (state.selectedDevice != null) RestorePreference(state, actions.onRestoreChanged)
    Spacer(Modifier.height(12.dp))
}

@Composable
internal fun ReadPreparation(onOpenSettings: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.home_prepare_heading), fontSize = 14.adaptiveSp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.home_prepare_hint), fontSize = 12.adaptiveSp, lineHeight = 19.adaptiveSp)
            TextButton(onOpenSettings) { Text(stringResource(R.string.home_permissions)) }
        }
    }
}
