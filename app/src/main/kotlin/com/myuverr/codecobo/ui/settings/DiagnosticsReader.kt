// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import android.app.ActivityManager
import android.app.ApplicationStartInfo
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.myuverr.codecobo.platform.AbsoluteVolumeAudio
import com.myuverr.codecobo.platform.AbsoluteVolumePreferences
import com.myuverr.codecobo.platform.BackgroundStatus
import com.myuverr.codecobo.platform.BatterySettings
import com.myuverr.codecobo.platform.BluetoothRuntime
import com.myuverr.codecobo.platform.CodecStatusService
import com.myuverr.codecobo.platform.CompanionAssociations
import com.myuverr.codecobo.platform.DevicePresence
import com.myuverr.codecobo.platform.DevicePresenceService
import com.myuverr.codecobo.platform.DiagnosticArchive
import com.myuverr.codecobo.platform.DiagnosticDevices
import com.myuverr.codecobo.platform.DiagnosticHistoryRead
import com.myuverr.codecobo.platform.DiagnosticJournal
import com.myuverr.codecobo.platform.DiagnosticProcessEvidence
import com.myuverr.codecobo.platform.DiagnosticReportSection
import com.myuverr.codecobo.platform.DiagnosticSnapshotFile
import com.myuverr.codecobo.platform.ProfileStore
import com.myuverr.codecobo.platform.RestoreService
import com.myuverr.codecobo.platform.RestoreTrace
import com.myuverr.codecobo.platform.ShizukuBridge
import com.myuverr.codecobo.platform.ShizukuSelection
import com.myuverr.codecobo.platform.StatusNotifications
import com.myuverr.codecobo.platform.diagnosticCodecLabels
import com.myuverr.codecobo.platform.diagnosticFields
import com.myuverr.codecobo.platform.isDiagnosticId
import java.io.IOException
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

internal class DiagnosticsReader(context: Context) {
    private val app = context.applicationContext

    suspend fun export(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext false
        val capture = currentCoroutineContext()
        val deviceTags = mutableMapOf<String, String>()
        val archive = DiagnosticArchive(System.currentTimeMillis(), ZoneId.systemDefault(), deviceTags::get)
        try {
            val file = try {
                DiagnosticSnapshotFile.open(app.cacheDir)
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
            file.use {
                val history = if (file == null) DiagnosticHistoryRead.Unavailable(DiagnosticJournal.SnapshotFailure.STORAGE_UNAVAILABLE)
                    else readDiagnosticJournal { runInterruptible { DiagnosticJournal.snapshot(app, file) } }
                val sampledAt = System.currentTimeMillis()
                val sections = describeCurrent(archive, deviceTags)
                runInterruptible {
                    capture.ensureActive()
                    val target = app.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("No document stream returned")
                    archive.write(target, history, sampledAt, sections, capture::ensureActive)
                }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            capture.ensureActive()
            false
        } catch (_: RuntimeException) {
            capture.ensureActive()
            false
        }
    }

    private suspend fun describeCurrent(
        archive: DiagnosticArchive, deviceTags: MutableMap<String, String>,
    ): List<DiagnosticReportSection> {
        val addresses = linkedSetOf<String>()
        val sections = mutableListOf<() -> DiagnosticReportSection>()
        fun alias(address: String?) = archive.device(address) ?: "unknown"
        fun activity() = checkNotNull(app.getSystemService(ActivityManager::class.java))

        fun record(title: String, text: () -> Result<String>) {
            sections += {
                text().fold(
                    onSuccess = { DiagnosticReportSection(title, it) },
                    onFailure = { DiagnosticReportSection(title, "unavailable exception=${it.javaClass.name}\n", true) },
                )
            }
        }
        suspend fun section(title: String, read: suspend StringBuilder.() -> Unit) {
            currentCoroutineContext().ensureActive()
            val text = diagnosticObservation { StringBuilder().apply { read() }.toString() }
            record(title) { text }
        }
        suspend fun <T> deviceSection(
            title: String, observe: suspend () -> T, addressesOf: (T) -> Iterable<String?>,
            write: StringBuilder.(T) -> Unit,
        ) {
            currentCoroutineContext().ensureActive()
            val state = diagnosticObservation {
                observe().also { addressesOf(it).mapNotNullTo(addresses, DiagnosticDevices::usableAddress) }
            }
            record(title) {
                state.fold(
                    onSuccess = { value -> diagnosticObservation { buildString { write(value) } } },
                    onFailure = { Result.failure(it) },
                )
            }
        }
        section("App build") {
            val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
            appendLine(diagnosticFields {
                code("app_version", info.versionName); number("version_code", info.longVersionCode)
                flag("debuggable", info.applicationInfo?.flags?.let { it and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 })
            }.values().reportText())
        }
        section("Android build") {
            appendLine(diagnosticFields {
                number("sdk", Build.VERSION.SDK_INT); code("android_release", Build.VERSION.RELEASE)
                code("system_build_id", Build.ID); code("manufacturer", Build.MANUFACTURER)
            }.values().reportText())
        }
        section("Permissions") {
            appendLine("bluetooth_connect=${BackgroundStatus.hasNearbyPermission(app)}" +
                " post_notifications=${StatusNotifications.hasPostPermission(app)}")
        }
        section("Bluetooth adapter") {
            val nearby = BackgroundStatus.hasNearbyPermission(app)
            val adapter = BackgroundStatus.observeAdapter(app, nearby)
            appendLine("adapter_present=${adapter.present}")
            if (adapter.present) {
                if (nearby) appendLine("enabled=${adapter.enabled}")
                else appendLine("enabled=unknown (Nearby devices permission missing)")
            }
        }
        section("Background policy") {
            val manager = activity()
            val state = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(state)
            val bucket = app.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket
            appendLine("process=${archive.process(RestoreTrace.process)} pid=${Process.myPid()} start_elapsed_ms=${Process.getStartElapsedRealtime()}" +
                " sampled_elapsed_ms=${SystemClock.elapsedRealtime()} importance=${androidDiagnosticValue(state.importance, processImportanceNames)}")
            appendLine("background_restricted=${manager.isBackgroundRestricted} standby_bucket=${androidDiagnosticValue(bucket, standbyBucketNames)}")
            appendLine("Transient freezing and vendor-specific background policy are not observed by this report.")
        }
        section("Battery exemption") {
            appendLine("battery_exempt=${BatterySettings.readExemption(app) ?: "unknown (service unavailable)"}")
        }
        section("Notifications") {
            val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
            val status = StatusNotifications.observeVisibility(manager)
            appendLine("system_allowed=${status.appAllowed} status_preference=${StatusNotifications.enabled(app)}" +
                " stored_issue_present=${StatusNotifications.error(app).isNotEmpty()}")
            fun channel(id: String, importance: Int?) {
                appendLine("channel=$id importance=${if (importance == null) "not_created" else androidDiagnosticValue(importance, channelImportanceNames)}")
            }
            channel(RestoreService.CHANNEL, manager.getNotificationChannel(RestoreService.CHANNEL)?.importance)
            channel(StatusNotifications.CHANNEL, status.channelImportance)
        }
        section("App services") {
            // Since API 26 Android reports only our own services. Absence is not an observation of why a service stopped.
            @Suppress("DEPRECATION")
            val running = DiagnosticProcessEvidence.read { activity().getRunningServices(16) }
            for (service in listOf(RestoreService::class.java, CodecStatusService::class.java, DevicePresenceService::class.java)) {
                val observed = running.firstOrNull { it.service.className == service.name }
                appendLine("service=${service.simpleName} " + if (observed == null) "state=not_reported"
                    else "started=${observed.started} foreground=${observed.foreground} pid=${observed.pid}")
            }
        }
        section("Shizuku") {
            val binder = Shizuku.getBinder()
            val server = ShizukuBridge.observeServer()
            val permission = if (server.legacyApi == false) ShizukuBridge.platformPermissionGranted() else null
            val association = server.authorized { permission }
            val volume = if (association == true) AbsoluteVolumeAudio.observeUidSupport() else association
            check(binder === Shizuku.getBinder() && (!server.alive || binder?.isBinderAlive == true)) {
                "Shizuku Binder changed during observation"
            }
            appendLine("selected=${ShizukuSelection(app).requested} binder_alive=${server.alive}" +
                " legacy_api=${server.legacyApi ?: "unknown"} api_version=${server.apiVersion ?: "unknown"}")
            appendLine("permission_reported_by_api=${permission ?: "unknown"}" +
                " association_authorized=${association ?: "unknown"} volume_access_eligible=${volume ?: "unknown"}")
        }
        deviceSection("Companion associations", observe = {
            CompanionAssociations.readOwn(app)
        }, addressesOf = { associations -> associations.orEmpty().map { it.deviceMacAddress?.toString() } }) { associations ->
            if (associations == null) appendLine("count=unknown (service unavailable)")
            else {
                appendLine("count=${associations.size}")
                for (info in associations) {
                    appendLine("association=${info.id} device=${alias(info.deviceMacAddress?.toString())}" +
                        " self_managed=${CompanionAssociations.selfManaged(info) ?: "unknown"}")
                }
            }
        }
        section("Companion presence registration") {
            appendLine(DevicePresence.describe(app))
        }
        deviceSection("Saved codec configurations", observe = {
            withTimeoutOrNull(DiagnosticJournal.WAIT_MILLIS) {
                runInterruptible { ProfileStore(app).diagnosticSnapshot() }
            } ?: throw IOException("Profile snapshot timed out")
        }, addressesOf = { profiles -> profiles.rows.map { it.stored.address } }) { profiles ->
            appendLine("restore_paused=${profiles.state.paused} revision_counter=${profiles.state.revision}" +
                " session_counter=${profiles.state.generation} profiles=${profiles.rows.size}")
            for (row in profiles.rows) {
                append("device=${alias(row.stored.address)} ")
                val profile = row.stored.profile()
                if (profile == null) {
                    appendLine("profile=invalid")
                    continue
                }
                append("restore_enabled=${profile.enabled} revision=${profile.revision} ")
                val target = diagnosticFields { target(profile.request) }.values()
                append(target.reportText())
                for ((key, value) in diagnosticCodecLabels("target", target)) {
                    append(" $key=")
                    if (value is String) append('"').append(value).append('"') else append(value)
                }
                val session = row.session
                if (session == null) appendLine(" stored_session=none")
                else appendLine(" stored_connected=${session.connected} session=${session.generation} attempted_revision=${session.attempted}")
            }
        }
        deviceSection("Saved absolute volume preferences", observe = {
            withTimeoutOrNull(DiagnosticJournal.WAIT_MILLIS) { AbsoluteVolumePreferences(app).read().keys }
                ?: throw IOException("Preference snapshot timed out")
        }, addressesOf = { it }) { addresses ->
            appendLine("disable_absolute_volume=${addresses.map(::alias).joinToString().ifEmpty { "none" }} (preference, not system state)")
        }
        deviceSection("A2DP connection observation", observe = {
            BluetoothRuntime.existing(app)?.volumeConnections()
        }, addressesOf = { it?.addresses.orEmpty() }) { sample ->
            if (sample == null) appendLine("connected=unknown (no current sample from the existing proxy)")
            else appendLine("connected=${sample.addresses.map(::alias).joinToString().ifEmpty { "none" }} proxy_generation=${sample.generation}")
        }
        deviceSection("Media route observation", observe = {
            val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
            val uses = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            val reported = audio.getAudioDevicesForAttributes(uses)
            reported.size to reported.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }.map { it.address }
        }, addressesOf = { it.second }) { (ports, a2dp) ->
            appendLine("public_audio_policy_ports=$ports a2dp_ports=${a2dp.size}" +
                " devices=${a2dp.map(::alias).joinToString().ifEmpty { "none_reported" }}")
            appendLine("Unmatched routes may not be returned by the public port API. These ports do not prove volume behavior.")
        }
        section("Recent Android process exits") {
            val records = DiagnosticProcessEvidence.read { activity().getHistoricalProcessExitReasons(app.packageName, 0, 16) }
            if (records.isEmpty()) appendLine("none_returned")
            for (record in records) {
                val id = record.processStateSummary?.toString(Charsets.US_ASCII)?.takeIf(::isDiagnosticId)
                appendLine("time=${archive.timestamp(record.timestamp)} pid=${record.pid}" +
                    " process=${id?.let(archive::process) ?: "unknown"}" +
                    " reason=${androidDiagnosticValue(record.reason, exitReasonNames)} status=${record.status}")
            }
            appendLine("Android retains a limited exit history. PID alone cannot identify a process instance.")
        }
        section("Recent Android process starts") {
            if (Build.VERSION.SDK_INT >= 35) append(DiagnosticProcessEvidence.read { describeStarts(activity()) })
            else appendLine("unavailable (requires Android 15 or later)")
        }

        // Keep the live observations, but do not assign any device alias before one batch has resolved their tags.
        deviceTags.putAll(DiagnosticDevices.tags.forExport(addresses))
        return sections.map { render ->
            currentCoroutineContext().ensureActive()
            render()
        }
    }

    @RequiresApi(35)
    private fun describeStarts(activity: ActivityManager): String = buildString {
        val starts = activity.getHistoricalProcessStartReasons(10)
        if (starts.isEmpty()) appendLine("none_returned")
        for (start in starts) {
            val launch = start.startupTimestamps[ApplicationStartInfo.START_TIMESTAMP_LAUNCH]
            appendLine("pid=${start.pid} reason=${androidDiagnosticValue(start.reason, AndroidStartValues.reasons)}" +
                " start_type=${androidDiagnosticValue(start.startType, AndroidStartValues.types)}" +
                " startup_state=${androidDiagnosticValue(start.startupState, AndroidStartValues.startupStates)}" +
                " platform_launch_monotonic_ns=${launch ?: "unknown"}")
        }
        appendLine("Platform startup timestamps are monotonic. PID reuse is possible; startup records do not show transient freezing.")
    }
}

private fun Map<String, Any?>.reportText(): String = entries.joinToString(" ") { (key, value) ->
    // References need archive aliases. Never format an internal value by calling its toString().
    val text = when (value) {
        is String, is Number, is Boolean -> value.toString()
        is Enum<*> -> value.name
        else -> "unknown"
    }
    "$key=$text"
}

private inline fun <T> diagnosticObservation(read: () -> T): Result<T> = try {
    Result.success(read())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: RuntimeException) {
    Result.failure(failure)
} catch (failure: LinkageError) {
    Result.failure(failure)
} catch (failure: IOException) {
    Result.failure(failure)
} catch (failure: PackageManager.NameNotFoundException) {
    Result.failure(failure)
}

internal suspend fun readDiagnosticJournal(read: suspend () -> DiagnosticHistoryRead.Retained): DiagnosticHistoryRead =
    try {
        read()
    } catch (failure: DiagnosticJournal.SnapshotUnavailable) {
        // A blocking read can translate interruption into a storage error.
        currentCoroutineContext().ensureActive()
        DiagnosticHistoryRead.Unavailable(failure.reason)
    }
