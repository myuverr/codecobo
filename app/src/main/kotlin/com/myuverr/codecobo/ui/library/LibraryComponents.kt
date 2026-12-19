// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.library

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.presentation.AudioText
import com.myuverr.codecobo.ui.components.PageNote

internal val LibraryCardShape = RoundedCornerShape(20.dp)

/** Gap between lines that describe the same value. */
internal val LibraryTightGap = 8.dp

/** Gap between blocks in a card, and between cards. */
internal val LibraryBlockGap = 12.dp

/** Padding inside a card; page gutters come from the window layout. */
internal val LibraryInset = 16.dp

private val LibraryConfigurationShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)

@Composable
internal fun libraryConfigurationShapes(hasRestore: Boolean): ListItemShapes {
    val native = ListItemDefaults.shapes()
    val straight = CornerSize(0.dp)
    // Only the card with a restore row shares its lower edge.
    fun contentShape(shape: Shape): Shape =
        if (hasRestore && shape is CornerBasedShape) shape.copy(bottomStart = straight, bottomEnd = straight) else shape
    return native.copy(
        shape = if (hasRestore) LibraryConfigurationShape else LibraryCardShape,
        selectedShape = contentShape(native.selectedShape),
        pressedShape = contentShape(native.pressedShape),
        focusedShape = contentShape(native.focusedShape),
        hoveredShape = contentShape(native.hoveredShape),
        draggedShape = contentShape(native.draggedShape),
    )
}

@Composable
internal fun SavedCodecSummary(profile: DeviceProfile, modifier: Modifier = Modifier, prominent: Boolean = false) {
    val resources = LocalResources.current
    val audio = AudioText(resources)
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val codecStyle = if (prominent) typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold)
        else typography.headlineSmall
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (prominent) 4.dp else LibraryTightGap)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(LibraryTightGap),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(CodecNames.saved(resources, profile), Modifier.alignByBaseline(),
                style = codecStyle, color = if (prominent) colors.primary else LocalContentColor.current)
            Text(audio.rate(profile.request.sampleRate), Modifier.alignByBaseline(),
                style = typography.bodyMedium.copy(textDirection = TextDirection.Ltr), color = colors.onSurfaceVariant)
        }
        val details = audio.details(profile.request)
        if (details.isNotEmpty()) Text(details,
            style = typography.bodySmall.copy(textDirection = TextDirection.Ltr), color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun ConnectionLabel(
    connected: Boolean?,
    style: TextStyle,
    offlineColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    if (connected == null) return
    Text(
        stringResource(if (connected) R.string.library_connected else R.string.library_offline),
        style = style, color = if (connected) MaterialTheme.colorScheme.primary else offlineColor,
    )
}

@Composable
internal fun LibraryReadStatus(state: LibraryState, includeVolume: Boolean = true) {
    if (if (includeVolume) state.readingSavedContent else state.readingProfiles) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if (state.profiles.readFailed) PageNote(stringResource(R.string.notice_profile_read_failed))
    if (includeVolume && state.volume.readFailed) PageNote(stringResource(R.string.library_volume_read_failed))
}

@Composable
internal fun AssociationReadStatus(status: AssociationStatus?) {
    when (status) {
        AssociationStatus.READING -> LinearProgressIndicator(Modifier.fillMaxWidth())
        AssociationStatus.UNAVAILABLE -> PageNote(stringResource(R.string.notice_association_read_failed))
        AssociationStatus.MISSING -> PageNote(stringResource(R.string.library_association_missing))
        else -> Unit
    }
}

/** The modifier targets the native switch, not its non-interactive label. */
@Composable
internal fun LibraryRestoreControl(
    profile: DeviceProfile,
    paused: Boolean,
    busy: Boolean,
    onChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    explainPause: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val checked = profile.enabled
    val namesPause = paused && explainPause
    val mutedHeading = paused && !explainPause
    val label = stringResource(R.string.library_restore_label, profile.name)
    val pausedDescription = if (paused) stringResource(R.string.library_restore_paused_description,
        stringResource(if (checked) R.string.library_restore_paused_on_hint else R.string.library_restore_paused_off_hint)) else null
    // No explicit minimum height: the switch already provides the touch target.
    Row(
        Modifier.fillMaxWidth().padding(horizontal = LibraryInset, vertical = LibraryTightGap),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(LibraryBlockGap),
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LibraryTightGap)) {
            if (namesPause) Icon(painterResource(R.drawable.ic_restore_pause), null, Modifier.size(16.dp))
            // The heading stays the same when paused; only the tone changes.
            Text(stringResource(if (namesPause) R.string.library_restore_paused_title else R.string.home_restore),
                style = MaterialTheme.typography.bodyMedium,
                // Muted enough to read as inactive, still legible on the paused card.
                color = if (mutedHeading) colors.onSurfaceVariant.copy(alpha = .8f) else LocalContentColor.current)
        }
        Switch(
            checked = checked, onCheckedChange = onChanged,
            enabled = !paused && !busy,
            modifier = modifier.semantics {
                contentDescription = label
                if (pausedDescription != null) stateDescription = pausedDescription
            },
            colors = SwitchDefaults.colors(checkedIconColor = colors.primary),
            thumbContent = {
                Icon(painterResource(if (checked) R.drawable.ic_choice_check else R.drawable.ic_restore_off),
                    null, Modifier.size(SwitchDefaults.IconSize))
            },
        )
    }
}
