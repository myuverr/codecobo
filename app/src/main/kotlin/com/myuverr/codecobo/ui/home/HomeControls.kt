// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.ui.platform.LocalResources
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.presentation.AudioText

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.ui.theme.adaptiveSp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.components.PageNote
import com.myuverr.codecobo.ui.theme.LocalWorkbenchColors

@Composable
internal fun DeviceSelector(state: HomeState, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val selected = state.selectedDevice

    val supporting: (@Composable () -> Unit)? = selected?.let {
        val hint = if (state.devices.size == 1) R.string.home_absolute_volume_hint
            else R.string.home_device_picker_hint
        { Text(stringResource(hint), style = MaterialTheme.typography.bodySmall) }
    }
    ListItem(
        onClick = onClick, enabled = !state.busy,
        modifier = modifier.fillMaxWidth().testTag("device").semantics { role = Role.Button },
        shapes = DeviceSelectorShapes,
        colors = deviceSelectorColors(),
        leadingContent = {
            DeviceLeadingIcon(R.drawable.ic_home_headphones, Modifier.testTag("device-artwork"))
        },
        supportingContent = supporting,
        trailingContent = {
            Icon(painterResource(R.drawable.ic_home_expand), null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
        },
        content = {
            Text(selected?.name ?: stringResource(R.string.home_select_device))
        },
    )
}

@Composable
internal fun RestorePreference(state: HomeState, profileNotice: HomeNotice?, actions: HomeActions) {
    val resources = LocalResources.current
    val audio = AudioText(resources)
    val colors = MaterialTheme.colorScheme
    val title = stringResource(R.string.home_restore)
    val caption = state.saved?.let { saved ->
        stringResource(R.string.home_saved_caption, CodecNames.saved(resources, saved), audio.rate(saved.request.sampleRate)) +
            audio.suffix(saved.request)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(32.dp).background(LocalWorkbenchColors.current.tint, RoundedCornerShape(13.dp, 9.dp, 14.dp, 9.dp)), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_home_restore), null, Modifier.size(20.dp).testTag("restore-icon"), tint = colors.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, fontSize = 12.adaptiveSp, lineHeight = 17.adaptiveSp, fontWeight = FontWeight.Medium)
            if (profileNotice != null) {
                PageNote(stringResource(profileNotice.title), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (state.hasAudioOptions) PageNote(stringResource(if (state.restoreEnabled)
                    R.string.home_restore_save_to_commit else R.string.home_apply_only_hint))
            } else if (caption != null) {
                Text(caption, modifier = Modifier.testTag("restore-saved"),
                    fontSize = 11.adaptiveSp, lineHeight = 17.adaptiveSp, color = colors.onSurfaceVariant)
            }
        }
        when {
            profileNotice == null -> RestoreSwitch(state, title, caption, actions.onRestoreChanged)
            profileNotice.reading -> LinearProgressIndicator(Modifier.width(40.dp))
            else -> profileNotice.action?.let { action ->
                val retryProfiles = stringResource(R.string.home_retry_profiles)
                HomeRecoveryAction(action, state, actions, prominent = false,
                    modifier = Modifier.semantics { contentDescription = retryProfiles })
            }
        }
    }
}

@Composable
private fun RestoreSwitch(state: HomeState, title: String, caption: String?, onRestoreChanged: (Boolean) -> Unit) {
    val savedCaption = caption ?: stringResource(R.string.home_restore_no_saved)
    val storedStatus = stringResource(if (state.saved?.enabled == true)
        R.string.home_restore_stored_on else R.string.home_restore_stored_off)
    val pending = state.restorePending
    val description = if (pending) stringResource(
        R.string.home_restore_pending_description, storedStatus,
        stringResource(if (state.restoreEnabled) R.string.home_restore_pending else R.string.home_restore_pending_off),
        stringResource(R.string.home_restore_save_to_commit), savedCaption,
    ) else stringResource(R.string.home_restore_state_description, storedStatus, savedCaption)
    Switch(
        checked = state.restoreEnabled, enabled = state.canEditRestore,
        onCheckedChange = onRestoreChanged,
        modifier = Modifier.testTag("auto-restore").semantics {
            contentDescription = title
            stateDescription = description
        },
        colors = SwitchDefaults.colors(checkedIconColor = MaterialTheme.colorScheme.primary),
        thumbContent = {
            Icon(painterResource(if (state.restoreEnabled) R.drawable.ic_choice_check else R.drawable.ic_restore_off),
                null, Modifier.size(SwitchDefaults.IconSize).testTag("preference-thumb"))
        },
    )
}
