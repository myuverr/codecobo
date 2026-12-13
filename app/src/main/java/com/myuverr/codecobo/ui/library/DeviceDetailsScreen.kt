// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.platform.BluetoothRepository
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.platform.VendorMode
import com.myuverr.codecobo.presentation.AudioText
import com.myuverr.codecobo.ui.components.*
import com.myuverr.codecobo.ui.home.HeadphoneIllustration
import com.myuverr.codecobo.ui.home.HeadphoneArtworkAspectRatio
import com.myuverr.codecobo.ui.preferences.AbsoluteVolumePreference
import com.myuverr.codecobo.ui.preferences.VolumePreferenceFeedback
import com.myuverr.codecobo.ui.theme.LocalWorkbenchColors

/** Illustration width; the box height follows the drawing's aspect ratio. */
private val DetailArtworkWidth = 122.dp

@Composable
internal fun DeviceDetailsScreen(
    state: LibraryState,
    detail: DeviceDetail,
    onBack: () -> Unit,
    onRestore: (String, Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onDelete: () -> Unit,
    onOpenAccess: () -> Unit,
    feedback: VolumePreferenceFeedback,
) {
    val address = detail.key.address
    val title = detail.name ?: address
        ?: detail.key.associationId?.let { stringResource(R.string.notice_unnamed_association, it) }
        ?: stringResource(R.string.notification_unnamed_device)
    val colors = MaterialTheme.colorScheme
    val profile = detail.saved
    val busy = state.connection?.busy == true
    val profileBusy = busy || !state.profilesKnown
    val paused = state.paused

    PageLayout(title, onBack = onBack) {
        LibraryReadStatus(state, includeVolume = address == null)
        AssociationReadStatus(state.associationStatus(detail.key))
        DeviceIdentity(detail)
        if (profile != null) {
            SectionLabel(stringResource(R.string.library_saved_target))
            Card(
                Modifier.fillMaxWidth(), shape = LibraryCardShape,
                colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
            ) {
                SavedCodecSummary(profile, Modifier.fillMaxWidth().padding(LibraryInset))
                // The two device-side switches belong to the preset: they are restored with it.
                val on = stringResource(R.string.library_switch_on)
                val off = stringResource(R.string.library_switch_off)
                val modes = address?.let { state.data.vendorModes[it] }.orEmpty()
                val hires = modes[VendorMode.HI_RES]
                val latency = modes[VendorMode.LOW_LATENCY]
                if (hires != null || latency != null) {
                    Text(stringResource(R.string.library_vendor_modes,
                        if (hires == true) on else off, if (latency == true) on else off),
                        Modifier.fillMaxWidth().padding(horizontal = LibraryInset),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (address != null) {
                    Text(stringResource(R.string.library_vendor_coverage,
                        state.data.vendorCovered[address].orEmpty().size),
                        Modifier.fillMaxWidth().padding(horizontal = LibraryInset).padding(bottom = LibraryInset),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (detail.connected == true) {
            if (profile != null) Spacer(Modifier.height(LibraryBlockGap))
            ActualOutput(detail.actual, busy)
        }
        if (profile != null) {
            Spacer(Modifier.height(LibraryBlockGap))
            Surface(shape = LibraryCardShape,
                color = if (paused) colors.surfaceContainerHighest else colors.surfaceContainerLow) {
                LibraryRestoreControl(profile, paused, profileBusy,
                    { onRestore(profile.address, it) }, Modifier.testTag("detail-restore"))
            }
        }
        if (address != null) {
            SectionLabel(stringResource(R.string.library_device_preferences))
            Card(
                Modifier.fillMaxWidth(), shape = LibraryCardShape,
                colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
            ) {
                AbsoluteVolumePreference(
                    address, detail.preferenceName, connected = detail.connected == true,
                    onOpenAccess = onOpenAccess, feedback = feedback,
                )
            }
            if (profile != null || !detail.key.fromLibrary) {
                CodecActions(detail.connected, profileBusy,
                    onEdit = { onEdit(address) }, onDelete = onDelete.takeIf { profile != null })
            }
        }
    }
}

@Composable
private fun DeviceIdentity(detail: DeviceDetail) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = LibraryBlockGap),
        horizontalArrangement = Arrangement.spacedBy(LibraryBlockGap), verticalAlignment = Alignment.CenterVertically,
    ) {
        HeadphoneIllustration(
            Modifier.width(DetailArtworkWidth).aspectRatio(HeadphoneArtworkAspectRatio).testTag("detail-artwork"),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(LibraryTightGap)) {
            ConnectionLabel(detail.connected, MaterialTheme.typography.bodyMedium,
                offlineColor = MaterialTheme.colorScheme.primary)
            val address = detail.key.address
            if (detail.name != null && address != null) SelectionContainer {
                Text(address, style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ActualOutput(actual: BluetoothRepository.Snapshot?, busy: Boolean) {
    val colors = MaterialTheme.colorScheme
    Card(
        Modifier.fillMaxWidth(), shape = LibraryCardShape,
        colors = CardDefaults.cardColors(containerColor =
            lerp(colors.surfaceContainerLow, LocalWorkbenchColors.current.tint, .55f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(LibraryInset),
            verticalArrangement = Arrangement.spacedBy(LibraryTightGap)) {
            Text(stringResource(if (busy && actual != null) R.string.library_actual_last else R.string.library_actual),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (actual == null) PageNote(stringResource(R.string.library_actual_unknown))
            else {
                val resources = LocalResources.current
                Text(AudioText(resources).codecLine(CodecNames.actual(resources, actual), actual.actual),
                    style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun CodecActions(
    connected: Boolean?,
    busy: Boolean,
    onEdit: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    Spacer(Modifier.height(LibraryBlockGap))
    Button(
        onClick = onEdit,
        modifier = Modifier.fillMaxWidth().testTag("edit-profile"),
        enabled = connected == true && !busy,
    ) {
        Icon(painterResource(R.drawable.ic_home_target), null, Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(if (connected == false) R.string.library_edit_offline else R.string.library_edit),
            style = MaterialTheme.typography.bodyMedium)
    }
    if (onDelete != null) {
        Spacer(Modifier.height(LibraryTightGap))
        TextButton(
            onClick = onDelete,
            enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("delete-profile"),
            colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
        ) {
            Text(stringResource(R.string.profile_delete), style = MaterialTheme.typography.bodyMedium)
        }
    }
    Spacer(Modifier.height(LibraryBlockGap))
}
