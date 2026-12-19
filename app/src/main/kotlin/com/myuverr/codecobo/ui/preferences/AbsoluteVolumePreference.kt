// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.preferences

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.platform.AbsoluteVolumeControl
import com.myuverr.codecobo.platform.AbsoluteVolumeControl.Access
import com.myuverr.codecobo.platform.AbsoluteVolumeControl.Notice
import com.myuverr.codecobo.ui.components.PageNote
import com.myuverr.codecobo.ui.components.PreferenceSwitch
import com.myuverr.codecobo.ui.components.SettingRow

@Composable
internal fun AbsoluteVolumePreference(
    address: String,
    name: String?,
    connected: Boolean,
    onOpenAccess: () -> Unit,
    feedback: VolumePreferenceFeedback = rememberVolumePreferenceFeedback(address),
) {
    val app = LocalContext.current.applicationContext
    val volume = remember(app) { AbsoluteVolumeControl.get(app) }
    val preferences by volume.preferences.collectAsState()
    val access by volume.access.collectAsState()
    val route by volume.preferenceRoute.collectAsState()
    LaunchedEffect(volume) { volume.refreshPreferences() }
    val saved = preferences.saved
    val checked = saved?.contains(address) == true
    val ready = access == Access.READY
    val message = when (val current = feedback.notice) {
        Notice.STORAGE_FAILED -> R.string.volume_save_failed
        Notice.NOT_APPLIED -> R.string.volume_not_applied
        is Notice.TurnedOff -> R.string.volume_turned_off.takeIf { !checked && current.route === route }
        null -> null
    }

    // An existing preference can always be removed, even after losing Shizuku access.
    val showSwitch = saved != null && (checked || ready)
    val showAccessLink = saved != null && !showSwitch
    val switchEnabled = address !in preferences.edits
    val summary = when {
        saved == null -> if (preferences.readFailed) R.string.volume_read_failed else R.string.volume_reading
        showAccessLink -> R.string.volume_access_required
        !ready -> R.string.volume_access_unavailable
        else -> message
    }
    val row = Modifier.heightIn(min = 48.dp).testTag("disable-absolute-volume")
    SettingRow(
        title = stringResource(R.string.volume_disable),
        description = summary?.let { stringResource(it) }.orEmpty(),
        enabled = showAccessLink || (showSwitch && switchEnabled),
        modifier = if (showSwitch) row.toggleable(checked, enabled = switchEnabled, role = Role.Switch) { value ->
            volume.setEnabled(address, value, name, connectedAtEdit = connected, onEditStarted = feedback::begin)
        } else row,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent, disabledContainerColor = Color.Transparent),
        onClick = onOpenAccess.takeIf { showAccessLink },
        trailing = if (showSwitch) ({ PreferenceSwitch(checked, switchEnabled) }) else null,
    )
    if (!ready && checked) {
        TextButton(onOpenAccess, Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(R.string.volume_check_access))
        }
    }
    if (!ready && message != null) {
        PageNote(stringResource(message), Modifier.padding(horizontal = 16.dp))
    }
}
