// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.ui.components.*

@Composable
internal fun AccessScreen(
    state: SettingsState,
    batteryExempt: Boolean?,
    bootAutoStart: Boolean,
    onBack: () -> Unit,
    onNearby: () -> Unit,
    onBattery: () -> Unit,
    onMode: () -> Unit,
    onBootAutoStart: (Boolean) -> Unit,
) {
    PageLayout(stringResource(R.string.settings_access), onBack = onBack) {
        SettingsGroup(
            listOf(
                SettingsItem(
                    title = stringResource(R.string.settings_nearby),
                    description = stringResource(R.string.settings_nearby_hint),
                    icon = R.drawable.ic_settings_nearby,
                    value = nearbyStatus(state),
                    onClick = onNearby,
                ),
                SettingsItem(
                    title = stringResource(R.string.settings_battery),
                    description = stringResource(R.string.settings_battery_hint),
                    icon = R.drawable.ic_settings_battery,
                    value = batteryStatus(batteryExempt),
                    onClick = onBattery,
                ),
                SettingsItem(
                    title = stringResource(R.string.settings_mode),
                    icon = R.drawable.ic_settings_bluetooth_connected,
                    value = modeName(state),
                    onClick = onMode,
                ),
                // Listening for the Bluetooth connection and applying the saved preset the moment a
                // known earbud connects is what makes the configuration work without opening the app.
                SettingsItem(
                    title = stringResource(R.string.library_boot_auto),
                    description = stringResource(R.string.settings_boot_auto_hint),
                    icon = R.drawable.ic_settings_bluetooth_connected,
                    trailing = {
                        PreferenceSwitch(bootAutoStart, true, Modifier.testTag("boot-autostart"),
                            stringResource(R.string.library_boot_auto), onBootAutoStart)
                    },
                ),
            ),
        )
        if (state.connection?.accessMode == ScreenState.AccessMode.AUTHORIZATION_FAILED) {
            PageNote(stringResource(R.string.notice_access_request_failed), Modifier.padding(top = 9.dp))
        }
    }
}

@Composable
private fun nearbyStatus(state: SettingsState): String = stringResource(
    when {
        state.connection == null -> R.string.settings_not_read
        state.connection.bluetoothPermission -> R.string.settings_allowed
        else -> R.string.settings_not_allowed
    },
)

@Composable
private fun batteryStatus(exempt: Boolean?): String = stringResource(
    when (exempt) {
        true -> R.string.settings_battery_on
        false -> R.string.settings_battery_off
        null -> R.string.settings_unreadable
    },
)
