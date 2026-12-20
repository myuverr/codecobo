// SPDX-License-Identifier: MPL-2.0

@file:Suppress("DEPRECATION") // These are names for platform values, including older observed codes.

package com.myuverr.codecobo.ui.settings

import android.annotation.SuppressLint
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import android.app.ApplicationStartInfo
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import androidx.annotation.RequiresApi

internal fun androidDiagnosticValue(value: Int?, names: Map<Int, String>): String =
    if (value == null) "unknown" else names[value]?.let { "$it($value)" } ?: value.toString()

internal val processImportanceNames = mapOf(
    RunningAppProcessInfo.IMPORTANCE_FOREGROUND to "FOREGROUND",
    RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE to "FOREGROUND_SERVICE",
    RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE_PRE_26 to "PERCEPTIBLE_PRE_26",
    RunningAppProcessInfo.IMPORTANCE_TOP_SLEEPING_PRE_28 to "TOP_SLEEPING_PRE_28",
    RunningAppProcessInfo.IMPORTANCE_VISIBLE to "VISIBLE",
    RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE to "PERCEPTIBLE",
    RunningAppProcessInfo.IMPORTANCE_SERVICE to "SERVICE",
    RunningAppProcessInfo.IMPORTANCE_TOP_SLEEPING to "TOP_SLEEPING",
    RunningAppProcessInfo.IMPORTANCE_CANT_SAVE_STATE to "CANT_SAVE_STATE",
    RunningAppProcessInfo.IMPORTANCE_CACHED to "CACHED",
    RunningAppProcessInfo.IMPORTANCE_EMPTY to "EMPTY",
    RunningAppProcessInfo.IMPORTANCE_GONE to "GONE",
)

internal val standbyBucketNames = mapOf(
    UsageStatsManager.STANDBY_BUCKET_ACTIVE to "ACTIVE",
    UsageStatsManager.STANDBY_BUCKET_WORKING_SET to "WORKING_SET",
    UsageStatsManager.STANDBY_BUCKET_FREQUENT to "FREQUENT",
    UsageStatsManager.STANDBY_BUCKET_RARE to "RARE",
    UsageStatsManager.STANDBY_BUCKET_RESTRICTED to "RESTRICTED",
)

internal val channelImportanceNames = mapOf(
    NotificationManager.IMPORTANCE_UNSPECIFIED to "UNSPECIFIED",
    NotificationManager.IMPORTANCE_NONE to "NONE",
    NotificationManager.IMPORTANCE_MIN to "MIN",
    NotificationManager.IMPORTANCE_LOW to "LOW",
    NotificationManager.IMPORTANCE_DEFAULT to "DEFAULT",
    NotificationManager.IMPORTANCE_HIGH to "HIGH",
    NotificationManager.IMPORTANCE_MAX to "MAX",
)

@SuppressLint("InlinedApi") // These integer constants do not require runtime field lookups on Android 13.
internal val exitReasonNames = mapOf(
    ApplicationExitInfo.REASON_UNKNOWN to "UNKNOWN",
    ApplicationExitInfo.REASON_EXIT_SELF to "EXIT_SELF",
    ApplicationExitInfo.REASON_SIGNALED to "SIGNALED",
    ApplicationExitInfo.REASON_LOW_MEMORY to "LOW_MEMORY",
    ApplicationExitInfo.REASON_CRASH to "CRASH",
    ApplicationExitInfo.REASON_CRASH_NATIVE to "CRASH_NATIVE",
    ApplicationExitInfo.REASON_ANR to "ANR",
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to "INITIALIZATION_FAILURE",
    ApplicationExitInfo.REASON_PERMISSION_CHANGE to "PERMISSION_CHANGE",
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "EXCESSIVE_RESOURCE_USAGE",
    ApplicationExitInfo.REASON_USER_REQUESTED to "USER_REQUESTED",
    ApplicationExitInfo.REASON_USER_STOPPED to "USER_STOPPED",
    ApplicationExitInfo.REASON_DEPENDENCY_DIED to "DEPENDENCY_DIED",
    ApplicationExitInfo.REASON_OTHER to "OTHER",
    ApplicationExitInfo.REASON_FREEZER to "FREEZER",
    ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE to "PACKAGE_STATE_CHANGE",
    ApplicationExitInfo.REASON_PACKAGE_UPDATED to "PACKAGE_UPDATED",
)

@RequiresApi(35)
internal object AndroidStartValues {
    val reasons = mapOf(
        ApplicationStartInfo.START_REASON_ALARM to "ALARM",
        ApplicationStartInfo.START_REASON_BACKUP to "BACKUP",
        ApplicationStartInfo.START_REASON_BOOT_COMPLETE to "BOOT_COMPLETE",
        ApplicationStartInfo.START_REASON_BROADCAST to "BROADCAST",
        ApplicationStartInfo.START_REASON_CONTENT_PROVIDER to "CONTENT_PROVIDER",
        ApplicationStartInfo.START_REASON_JOB to "JOB",
        ApplicationStartInfo.START_REASON_LAUNCHER to "LAUNCHER",
        ApplicationStartInfo.START_REASON_LAUNCHER_RECENTS to "LAUNCHER_RECENTS",
        ApplicationStartInfo.START_REASON_OTHER to "OTHER",
        ApplicationStartInfo.START_REASON_PUSH to "PUSH",
        ApplicationStartInfo.START_REASON_SERVICE to "SERVICE",
        ApplicationStartInfo.START_REASON_START_ACTIVITY to "START_ACTIVITY",
    )

    val types = mapOf(
        ApplicationStartInfo.START_TYPE_UNSET to "UNSET",
        ApplicationStartInfo.START_TYPE_COLD to "COLD",
        ApplicationStartInfo.START_TYPE_WARM to "WARM",
        ApplicationStartInfo.START_TYPE_HOT to "HOT",
    )

    val startupStates = mapOf(
        ApplicationStartInfo.STARTUP_STATE_STARTED to "STARTED",
        ApplicationStartInfo.STARTUP_STATE_ERROR to "ERROR",
        ApplicationStartInfo.STARTUP_STATE_FIRST_FRAME_DRAWN to "FIRST_FRAME_DRAWN",
    )
}
