// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.runtime.Immutable
import com.myuverr.codecobo.core.CodecId

@Immutable
internal class HomeActions(
    val onDeviceSelected: (String) -> Unit,
    val onAssociateDevice: (String) -> Unit,
    val onReloadAudioOptions: (String) -> Unit,
    val onRetryBluetooth: () -> Unit,
    val onRetryProfiles: () -> Unit,
    val onCodecSelected: (CodecId) -> Unit,
    val onParameterSelected: (ParameterEdit) -> Unit,
    val onOpenBluetooth: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenDeviceAccess: () -> Unit,
    val onRestoreChanged: (Boolean) -> Unit,
    val onOpenProbe: (String) -> Unit,
    val onDismissProbeIntro: (String) -> Unit,
)
