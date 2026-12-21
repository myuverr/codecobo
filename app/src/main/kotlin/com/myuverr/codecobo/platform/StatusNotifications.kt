// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import androidx.annotation.MainThread
import androidx.core.content.edit

/** Stores notification consent and dispatches the read-only status observer. */
internal object StatusNotifications {
    const val CHANNEL = "codec_status"
    const val ID = 43
    private val checks = StatusNotificationChecks()

    fun preferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("status_notification", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = preferences(context).getBoolean("enabled", false)

    fun generation(context: Context): Long = preferences(context).getLong("generation", 0)

    fun error(context: Context): String = preferences(context).getString("error", "").orEmpty()

    @MainThread
    fun note(context: Context, message: String?) {
        val safe = message.orEmpty().take(2048)
        if (safe != error(context)) preferences(context).edit { putString("error", safe) }
    }

    fun beginCheck(epoch: Long) = checks.begin(epoch)

    @MainThread
    fun noteIfCurrent(context: Context, ticket: StatusNotificationChecks.Ticket, message: String, current: () -> Boolean) {
        checks.apply(ticket, enabledEpoch(context), current) {
            note(context, message)
            true
        }
    }

    data class SystemVisibility(val appAllowed: Boolean, val channelImportance: Int?) {
        val allowsStatus get() = appAllowed && channelImportance != NotificationManager.IMPORTANCE_NONE
    }

    fun observeVisibility(manager: NotificationManager): SystemVisibility {
        val channel = manager.getNotificationChannel(CHANNEL)
        return SystemVisibility(manager.areNotificationsEnabled(), channel?.importance)
    }

    fun hasPostPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** False means blocked; a failed query must not revoke an enabled preference. */
    fun visible(context: Context): Boolean {
        if (!hasPostPermission(context)) return false
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java)) {
            "Notification manager unavailable"
        }
        return observeVisibility(manager).allowsStatus
    }

    fun nearby(context: Context): Boolean = BackgroundStatus.hasNearbyPermission(context)

    @MainThread
    fun start(context: Context): Boolean {
        if (enabled(context)) return ensureRunning(context)
        return try {
            if (!visible(context) || !nearby(context)) {
                return fail(context, "Not enabled: Nearby devices permission and visible notifications required")
            }
            if (context.getSystemService(BluetoothManager::class.java)?.adapter == null) {
                return fail(context, "No Bluetooth adapter")
            }
            val epoch = nextGeneration(context)
            val saved = preferences(context).edit()
                .putLong("generation", epoch)
                .putBoolean("enabled", true)
                .putString("error", "")
                .commit()
            if (!saved) return fail(context, "Cannot save notification preference")
            DevicePresence.sync(context)
            ensureRunning(context)
        } catch (error: RuntimeException) {
            fail(context, "Cannot start status notification: $error")
        }
    }

    @MainThread
    fun ensureRunning(context: Context): Boolean {
        val epoch = enabledEpoch(context) ?: return false
        return applyRefresh(context, prepareRefresh(context, epoch))
    }

    fun prepareRefresh(context: Context, epoch: Long) =
        checks.read(epoch) { nearby(context) && visible(context) }

    @MainThread
    fun applyRefresh(
        context: Context, refresh: StatusNotificationChecks.Refresh,
        requestCurrent: () -> Boolean = { true }, connectionCurrent: () -> Boolean = { true },
    ): Boolean =
        checks.applyRefresh(
            refresh, enabledEpoch(context), requestCurrent, connectionCurrent,
            allowed = { epoch ->
                try {
                    context.startForegroundService(command(context, CodecStatusService.REFRESH, epoch))
                    true
                } catch (error: RuntimeException) {
                    note(context, "Status service dispatch failed: ${error.javaClass.simpleName}")
                    RestoreTrace.failure(context, "", "codec_status_service", "notification.dispatch_failed", error)
                    false
                }
            },
            denied = { fail(context, "Notification or Nearby devices permission revoked") },
            unavailable = { error ->
                val reason = "Cannot check status notification visibility: $error"
                RestoreTrace.failure(context, "", "codec_status_service", "notification.visibility_failed", error)
                note(context, reason)
                stopObserver(context, reason)
            },
        )

    @MainThread
    fun checkObserverAccess(
        context: Context, epoch: Long, query: () -> Boolean, denied: () -> Unit, unavailable: (Throwable) -> Unit,
    ): Boolean {
        val refresh = checks.read(epoch, query)
        return checks.applyRefresh(refresh, enabledEpoch(context), allowed = { true }, denied = denied, unavailable = unavailable)
    }

    @MainThread
    private fun fail(context: Context, reason: String): Boolean {
        try {
            disable(context, reason)
        } finally {
            stopObserver(context, reason)
        }
        return false
    }

    @MainThread
    private fun stopObserver(context: Context, reason: String) {
        try {
            context.stopService(Intent(context, CodecStatusService::class.java))
        } catch (error: RuntimeException) {
            note(context, "$reason; status service stop failed: $error")
        }
    }

    @MainThread
    fun beginEnable(context: Context): Long {
        val next = preferences(context).getLong("intent", 0) + 1
        val saved = preferences(context).edit().putLong("intent", next).putBoolean("wanted", true).commit()
        check(saved) { "Cannot save notification consent request" }
        return next
    }

    fun pending(context: Context, token: Long): Boolean = token > 0 &&
        preferences(context).getLong("intent", 0) == token && preferences(context).getBoolean("wanted", false)

    @MainThread
    fun completeEnable(context: Context, token: Long) {
        if (pending(context, token)) preferences(context).edit { putBoolean("wanted", false) }
    }

    @MainThread
    fun disable(context: Context, reason: String) {
        val epoch = nextGeneration(context)
        val saved = preferences(context).edit()
            .putBoolean("enabled", false)
            .putBoolean("wanted", false)
            .putLong("generation", epoch)
            .commit()
        note(context, if (saved) reason else "$reason; disabling preference could not be saved")
        DevicePresence.sync(context)
    }

    @MainThread
    fun stop(context: Context) {
        disable(context, "")
        stopObserver(context, "Explicit stop")
    }

    private fun nextGeneration(context: Context): Long = generation(context).let {
        if (it == Long.MAX_VALUE) 1 else it + 1
    }

    private fun enabledEpoch(context: Context): Long? = generation(context).takeIf { enabled(context) }

    private fun command(context: Context, action: String, epoch: Long): Intent {
        val uri = Uri.Builder()
            .scheme("codec-status")
            .authority(context.packageName)
            .appendPath(epoch.toString())
            .appendPath(action)
            .build()
        return Intent(context, CodecStatusService::class.java)
            .setAction(action)
            .setData(uri)
            .putExtra("generation", epoch)
    }
}
