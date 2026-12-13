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
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.platform.VendorMode
import com.myuverr.codecobo.presentation.AudioText
import com.myuverr.codecobo.ui.components.*
import com.myuverr.codecobo.ui.home.HeadphoneIllustration
import com.myuverr.codecobo.ui.home.HeadphoneArtworkAspectRatio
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
    onBootAutoStart: (Boolean) -> Unit,
) {
    val audio = AudioText(LocalResources.current)
    val colors = MaterialTheme.colorScheme
    val name = detail.name
        ?: detail.key.address?.let { stringResource(R.string.notice_unnamed_device, it.takeLast(5)) }
        ?: detail.key.associationId?.let { stringResource(R.string.notice_unnamed_association, it) }
        ?: stringResource(R.string.notification_unnamed_device)
    val profile = detail.saved
    val busy = state.connection?.busy == true
    val paused = state.data.restorePaused
    PageLayout(name, onBack = onBack) {
        state.data.readError?.let {
            PageNote(stringResource(R.string.notice_profile_read_failed), Modifier.padding(bottom = LibraryBlockGap))
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(bottom = LibraryBlockGap),
            horizontalArrangement = Arrangement.spacedBy(LibraryBlockGap), verticalAlignment = Alignment.CenterVertically,
        ) {
            HeadphoneIllustration(
                Modifier.width(DetailArtworkWidth).aspectRatio(HeadphoneArtworkAspectRatio).testTag("detail-artwork"),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(LibraryTightGap)) {
                Text(stringResource(if (detail.connected) R.string.library_connected else R.string.library_offline),
                    style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                detail.key.address?.let { address ->
                    SelectionContainer {
                        Text(address, style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                            color = colors.onSurfaceVariant)
                    }
                }
            }
        }
        Card(
            Modifier.fillMaxWidth(), shape = LibraryCardShape,
            colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
        ) {
            Column(Modifier.fillMaxWidth().padding(LibraryInset),
                verticalArrangement = Arrangement.spacedBy(LibraryTightGap)) {
                Text(stringResource(R.string.library_saved_target), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
                if (profile == null) Text(stringResource(R.string.library_no_saved), style = MaterialTheme.typography.bodyMedium)
                else FlowRow(horizontalArrangement = Arrangement.spacedBy(LibraryTightGap)) {
                    Text(CodecNames.saved(LocalResources.current, profile), Modifier.alignByBaseline(), style = MaterialTheme.typography.headlineSmall)
                    Text(audio.rate(profile.request.sampleRate), Modifier.alignByBaseline(),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                val savedDetails = profile?.request?.let { audio.details(it) }.orEmpty()
                if (savedDetails.isNotEmpty()) Text(savedDetails, style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
                // The two device-side switches belong to the preset: they are restored with it.
                val address = detail.key.address
                if (address != null) {
                    val modes = state.data.vendorModes[address].orEmpty()
                    val on = stringResource(R.string.library_switch_on)
                    val off = stringResource(R.string.library_switch_off)
                    val hires = modes[VendorMode.HI_RES]
                    val latency = modes[VendorMode.LOW_LATENCY]
                    if (hires != null || latency != null) {
                        Text(stringResource(R.string.library_vendor_modes,
                            if (hires == true) on else off, if (latency == true) on else off),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Text(stringResource(R.string.library_vendor_coverage,
                        state.data.vendorCovered[address].orEmpty().size),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    // Boot start and the reconnect restore together are what makes the preset apply
                    // without opening the app; the first is the app-level switch for that pair.
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.library_boot_auto), Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        PreferenceSwitch(state.data.bootAutoStart, !busy,
                            stringResource(R.string.library_boot_auto), onBootAutoStart,
                            Modifier.testTag("boot-autostart"))
                    }
                }
            }
        }
        if (detail.connected) {
            Spacer(Modifier.height(LibraryBlockGap))
            Card(
                Modifier.fillMaxWidth(), shape = LibraryCardShape,
                colors = CardDefaults.cardColors(containerColor =
                    lerp(colors.surfaceContainerLow, LocalWorkbenchColors.current.tint, .55f)),
            ) {
                Column(Modifier.fillMaxWidth().padding(LibraryInset),
                    verticalArrangement = Arrangement.spacedBy(LibraryTightGap)) {
                    Text(stringResource(if (busy && detail.actual != null) R.string.library_actual_last else R.string.library_actual),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    val actual = detail.actual
                    if (actual == null) PageNote(stringResource(R.string.library_actual_unknown))
                    else Text(audio.codecLine(CodecNames.actual(LocalResources.current, actual), actual.actual),
                        style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        Spacer(Modifier.height(LibraryBlockGap))
        Surface(shape = LibraryCardShape,
            color = if (paused) colors.surfaceContainerHighest else colors.surfaceContainerLow) {
            LibraryRestoreControl(profile, paused, busy,
                { enabled -> profile?.let { onRestore(it.address, enabled) } },
                Modifier.testTag("detail-restore"))
        }
        Spacer(Modifier.height(LibraryBlockGap))
        Button(
            onClick = { detail.key.address?.let(onEdit) },
            modifier = Modifier.fillMaxWidth().testTag("edit-profile"),
            enabled = detail.connected && detail.key.address != null && !busy,
        ) {
            Icon(painterResource(R.drawable.ic_home_target), null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(if (detail.connected) R.string.library_edit else R.string.library_edit_offline),
                style = MaterialTheme.typography.bodyMedium)
        }
        if (profile != null) {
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
}
