// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager

internal object BackgroundStatus {
    fun bluetoothReady(context: Context): Boolean {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            return false
        return try {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        } catch (_: RuntimeException) {
            false
        }
    }

    fun describe(context: Context, profiles: ProfileDiagnostics?): String = buildString {
        append("restore_paused=").append(profiles?.paused?.toString() ?: "unknown")
        append("\nrestore_policy=per_device_connection_events")
        append("\nbluetooth_connect_permission=").append(
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED,
        )
        try {
            val power = context.getSystemService(PowerManager::class.java)
            append("\nbattery_exempt=").append(
                power?.isIgnoringBatteryOptimizations(context.packageName)?.toString() ?: "unknown",
            )
        } catch (error: RuntimeException) {
            append("\nbattery_exempt=unknown exception=").append(error.javaClass.name)
        }
        append("\nnotification_permission=").append(
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        )
        try {
            val notifications = context.getSystemService(NotificationManager::class.java)
            append("\nnotifications_enabled=").append(notifications?.areNotificationsEnabled()?.toString() ?: "unknown")
            for (id in listOf(RestoreService.CHANNEL, StatusNotifications.CHANNEL)) {
                val channel = notifications?.getNotificationChannel(id)
                val importance = when {
                    notifications == null -> "unknown"
                    channel == null -> "not_created"
                    else -> channel.importance.toString()
                }
                append("\nchannel=").append(id).append(" importance=").append(importance)
            }
        } catch (error: RuntimeException) {
            append("\nnotifications_read=failed exception=").append(error.javaClass.name)
        }
        append("\nstatus_notification_enabled=").append(StatusNotifications.enabled(context))
        append("\nstatus_notification_policy=enabled_foreground_observer")
        append('\n').append(DevicePresence.describe(context))
        append("\nstatus_error_text=").append(if (StatusNotifications.error(context).isEmpty()) "none" else "retained_not_exported")
        append("\nbackground_error_text=").append(when (profiles?.hasBackgroundError) {
            true -> "retained_not_exported"
            false -> "none"
            null -> "unknown"
        })
        append("\noem_background_policy=not_observed (standard exemption does not prove OEM approval)\n")
    }
}
