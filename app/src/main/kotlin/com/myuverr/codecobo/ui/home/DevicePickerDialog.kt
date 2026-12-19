// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.components.ChoiceSheetItem
import com.myuverr.codecobo.ui.components.SectionLabel
import com.myuverr.codecobo.ui.preferences.AbsoluteVolumePreference
import kotlinx.coroutines.launch

private val PickerContentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)
private val PickerTitleGap = 16.dp
private val PickerCloseGap = 12.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DevicePickerDialog(
    state: HomeState, onDismiss: () -> Unit, onSelected: (String) -> Unit, onOpenAccess: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    val scope = rememberCoroutineScope()
    val devices = state.devices
    ModalBottomSheet(sheetState = sheetState, onDismissRequest = onDismiss) {
        val groupColor = MaterialTheme.colorScheme.surfaceContainerHigh
        val deviceColors = ListItemDefaults.segmentedColors(containerColor = groupColor)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(PickerContentPadding)) {
            Text(
                stringResource(R.string.home_connected_devices),
                Modifier.padding(bottom = PickerTitleGap).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            Column(
                Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                for ((index, device) in devices.withIndex()) key(device.address) {
                    ChoiceSheetItem(
                        title = device.name,
                        selected = device.address == state.selectedAddress,
                        tag = "device-choice-${device.address}",
                        description = device.address,
                        enabled = !state.busy,
                        shapes = ListItemDefaults.segmentedShapes(index, devices.size),
                        colors = deviceColors,
                        leading = { Icon(painterResource(R.drawable.ic_home_headphones), null) },
                        onClick = { onSelected(device.address) },
                    )
                }
            }
            state.selectedDevice?.let { selected ->
                key(selected.address) {
                    val textInset = ListItemDefaults.ContentPadding.calculateStartPadding(LocalLayoutDirection.current)
                    SectionLabel(
                        stringResource(R.string.home_device_preferences_for, selected.name),
                        modifier = Modifier.padding(horizontal = textInset),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Card(
                        Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = groupColor),
                    ) {
                        AbsoluteVolumePreference(
                            selected.address, selected.knownName ?: state.saved?.name,
                            connected = true, onOpenAccess = onOpenAccess,
                        )
                    }
                }
            }
            TextButton(
                onClick = { scope.launch { sheetState.hide(); onDismiss() } },
                modifier = Modifier.padding(top = PickerCloseGap).fillMaxWidth(),
            ) {
                Text(stringResource(R.string.home_close))
            }
        }
    }
}
