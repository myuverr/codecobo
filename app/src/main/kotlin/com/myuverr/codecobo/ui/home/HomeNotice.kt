// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.annotation.StringRes
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.DeviceListStatus
import com.myuverr.codecobo.controller.HomeAssociation
import com.myuverr.codecobo.platform.ProfileObservation

internal data class HomeNotice(
    @StringRes val title: Int,
    @StringRes val description: Int? = null,
    val action: HomeRecovery? = null,
    val reading: Boolean = false,
)

internal enum class HomeRecovery(@StringRes val label: Int) {
    BLUETOOTH_SETTINGS(R.string.home_bluetooth),
    NEARBY_ACCESS(R.string.home_permissions),
    DEVICE_ACCESS(R.string.home_permissions),
    ASSOCIATE(R.string.home_associate),
    RETRY_ASSOCIATION(R.string.home_associate_retry),
    RELOAD_AUDIO(R.string.home_options_reload),
    RETRY_BLUETOOTH(R.string.home_retry),
    RETRY_PROFILES(R.string.home_retry),
}

internal val HomeState.deviceNotice: HomeNotice?
    get() {
        val connection = screen ?: return HomeNotice(R.string.home_loading_title, reading = true)
        if (!connection.bluetoothPermission) return HomeNotice(
            R.string.home_permission_title, R.string.home_permission_hint, HomeRecovery.NEARBY_ACCESS,
        )
        if (!hasConnectedDevices) return when (connection.deviceListStatus) {
            DeviceListStatus.UNREAD, DeviceListStatus.READING, DeviceListStatus.WAITING_FOR_BLUETOOTH, DeviceListStatus.WAITING_FOR_PROXY ->
                HomeNotice(R.string.home_loading_title, reading = true)
            DeviceListStatus.FAILED -> HomeNotice(R.string.home_devices_read_failed, action = HomeRecovery.RETRY_BLUETOOTH)
            DeviceListStatus.PROXY_TIMED_OUT ->
                HomeNotice(R.string.home_bluetooth_audio_not_ready, action = HomeRecovery.BLUETOOTH_SETTINGS)
            DeviceListStatus.BLUETOOTH_OFF -> HomeNotice(R.string.home_bluetooth_off, action = HomeRecovery.BLUETOOTH_SETTINGS)
            DeviceListStatus.NO_ADAPTER -> HomeNotice(R.string.home_bluetooth_unavailable)
            DeviceListStatus.READ -> HomeNotice(R.string.home_disconnected, action = HomeRecovery.BLUETOOTH_SETTINGS)
        }
        if (changingDevice) return if (hasDeviceContent) null else HomeNotice(R.string.home_switching_device, reading = true)
        if (connection.connectedSelection == null) return HomeNotice(R.string.home_connected_devices)
        val accessMissing = connection.shizukuRequested && !connection.shizukuReady
        return when (connection.homeAssociation) {
            HomeAssociation.REQUIRED, HomeAssociation.PAUSED -> HomeNotice(
                if (connection.homeAssociation == HomeAssociation.PAUSED) R.string.home_association_paused
                else R.string.home_association_required,
                R.string.home_association_hint,
                if (accessMissing) HomeRecovery.DEVICE_ACCESS else HomeRecovery.ASSOCIATE,
            )
            HomeAssociation.FAILED -> HomeNotice(R.string.home_association_failed,
                action = if (accessMissing) HomeRecovery.DEVICE_ACCESS else HomeRecovery.RETRY_ASSOCIATION)
            HomeAssociation.CHECKING ->
                if (hasAudioOptions) null else HomeNotice(R.string.controller_checking_association, reading = true)
            HomeAssociation.REQUESTING ->
                if (hasAudioOptions) null else HomeNotice(R.string.home_association_requesting, reading = true)
            HomeAssociation.ASSOCIATED, HomeAssociation.UNCHECKED -> when {
                hasAudioOptions -> null
                connection.readingAudioOptions -> HomeNotice(R.string.home_switching_device, reading = true)
                connection.homeAssociation == HomeAssociation.ASSOCIATED ->
                    HomeNotice(R.string.home_options_unavailable, action = HomeRecovery.RELOAD_AUDIO)
                hasDeviceContent -> null
                else -> HomeNotice(R.string.home_audio_options)
            }
        }
    }

internal val HomeState.profileNotice: HomeNotice?
    get() = when {
        screen?.connectedSelection == null || facts != null -> null
        profiles.readFailed -> HomeNotice(R.string.home_profiles_read_failed, action = HomeRecovery.RETRY_PROFILES)
        profiles == ProfileObservation.Reading || hasAudioOptions ->
            HomeNotice(R.string.home_profiles_loading, reading = true)
        else -> null
    }
