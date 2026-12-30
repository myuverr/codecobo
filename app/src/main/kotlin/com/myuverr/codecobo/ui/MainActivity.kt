// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.CodecController
import com.myuverr.codecobo.controller.LhdcProbeViewModel
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.ScreenState.OperationFailure
import com.myuverr.codecobo.platform.AbsoluteVolumeControl
import com.myuverr.codecobo.platform.AssociationPreferences
import com.myuverr.codecobo.platform.BatterySettings
import com.myuverr.codecobo.platform.ConsentResult
import com.myuverr.codecobo.platform.DevicePresence
import com.myuverr.codecobo.platform.ProfileObservation
import com.myuverr.codecobo.platform.ProfileStore
import com.myuverr.codecobo.platform.RestoreService
import com.myuverr.codecobo.platform.RestoreTrace
import com.myuverr.codecobo.ui.home.HomeSubmission
import com.myuverr.codecobo.ui.home.HomeViewModel
import com.myuverr.codecobo.ui.management.ManagementLoader
import com.myuverr.codecobo.ui.management.ManagementReader
import com.myuverr.codecobo.ui.settings.DiagnosticsReader
import com.myuverr.codecobo.ui.settings.DiagnosticsViewModel
import com.myuverr.codecobo.ui.theme.prepareWindowTheme
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class MainActivity : ComponentActivity(), LibraryPanel.Actions, SettingsPanel.Actions {
    private val uiTraceId = RestoreTrace.id()
    private val home by lazy { ViewModelProvider(this)[HomeViewModel.SavedDraftViewModelKey, HomeViewModel::class] }
    private val probe by lazy { ViewModelProvider(this)[LhdcProbeViewModel::class] }
    private val diagnostics by lazy { ViewModelProvider(this)[DiagnosticsViewModel::class] }
    private lateinit var library: LibraryPanel
    private lateinit var settings: SettingsPanel
    private lateinit var controller: CodecController
    private lateinit var reportClearListener: AutoCloseable
    private lateinit var management: ManagementLoader
    private lateinit var notificationControl: StatusNotificationControl
    private val absoluteVolume by lazy { AbsoluteVolumeControl.get(this) }
    private var volumeObservation: AutoCloseable? = null
    private val nearbyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        controller.refresh()
        RestoreService.requestCheck(this, null, "nearby_permission_returned")
        absoluteVolume.check("nearby_permission_returned")
        refreshManagement()
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationControl.permissionResult()
        controller.refresh()
    }
    private val createLogsDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val owner = diagnostics
        if (owner.pickerReturned(hasTarget = uri != null) && uri != null) {
            val reader = DiagnosticsReader(applicationContext)
            owner.viewModelScope.launch { owner.exportFinished(reader.export(uri)) }
        }
    }
    private lateinit var profileFacts: StateFlow<ProfileObservation>
    private var associationResult: ((ConsentResult, pauseSuperseded: Boolean) -> Unit)? = null
    private var resumed = false
    private var closed = false
    private var lastAuthorization = ScreenState.Authorization.IDLE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prepareWindowTheme(this)
        RestoreTrace.event(this, uiTraceId, "activity", "activity.created")
        profileFacts = ProfileStore(this).facts()
        library = LibraryPanel(this, this, profileFacts)
        settings = SettingsPanel(this, this, profileFacts, diagnostics)
        home.attachController()
        val restoredConsent = home.launchedConsent
        restoredConsent?.let { ASSOCIATION_CODES.accumulateAndGet(it.requestCode, ::maxOf) }
        controller = CodecController(this, savedInstanceState?.getString("selectedDevice"), ::openAssociation,
            restoredHomeConsentAddress = restoredConsent?.takeIf { it.affectsHome }?.address,
            homeInteractive = { resumed && hasWindowFocus() && home.launchedConsent == null }, listener = ::render)
        reportClearListener = LhdcProbeViewModel.observeClears(controller::probeReportCleared)
        management = ManagementLoader(ManagementReader(this))
        notificationControl = StatusNotificationControl(
            this, savedInstanceState,
            requestPermission = { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) },
            onNearbyMissing = {
                Toast.makeText(this, R.string.notice_status_nearby_required, Toast.LENGTH_LONG).show()
            },
        ) { state ->
            settings.renderNotification(state)
            management.refresh()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                profileFacts.collect {
                    render(controller.state())
                    management.refresh()
                }
            }
        }
        setContent {
            AppNavigation(
                home, probe, library, settings, management,
                refreshManagement = ::refreshManagement,
                onSelectDevice = controller::select,
                onHomeVisibility = controller::homeVisibility,
                onHomeOccluded = controller::homeOccluded,
                onAssociateDevice = controller::retryHomeAssociation,
                onReloadAudioOptions = controller::reloadAudioOptions,
                onRetryBluetooth = controller::retryBluetooth,
                onRetryProfiles = ::retryProfiles,
                onSubmit = ::submit,
                onOpenBluetooth = ::openBluetooth,
                onOpenProbe = ::openProbe,
                onStartProbe = ::startProbe,
                onClearProbe = ::clearProbe,
                onDismissProbeIntro = controller::dismissProbeIntro,
                onAcknowledgeConfigurationFailure = controller::acknowledgeConfigurationFailure,
                onNearby = ::nearby,
            )
        }
        render(controller.state())
        if (savedInstanceState == null && !getPreferences(MODE_PRIVATE).getBoolean("askedBluetooth", false)) nearby()
    }

    private fun render(state: ScreenState) {
        if (closed) return
        probe.reconcileSelection(state, state.devicesKnown)
        home.updateSources(state, profileFacts.value)
        library.render(state, state.devicesKnown)
        settings.render(state)
        if (::notificationControl.isInitialized) settings.renderNotification(notificationControl.state())
        val authorization = state.authorization
        if (authorization != lastAuthorization && authorization.failureMessage != 0) {
            Toast.makeText(this, authorization.failureMessage, Toast.LENGTH_LONG).show()
        }
        lastAuthorization = authorization
    }

    private fun submit(submission: HomeSubmission) = when (submission) {
        is HomeSubmission.DisableRestore -> enabled(submission.address, false)
        is HomeSubmission.Submit -> {
            val state = home.state
            controller.submit(submission.address, submission.request, submission.intent, state.parameters.submissionProbeSource,
                ::submissionCompleted) { id -> home.submissionAccepted(id, state.editor) }
        }
    }

    private fun submissionCompleted(text: String) {
        if (closed) return
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        management.refresh()
    }

    private fun openProbe(address: String) {
        val screen = controller.state()
        if (screen.busy || !screen.canDiscoverProbe(address)) return
        controller.homeOccluded()
        probe.open(address)
        screen.submissionFeedback?.let(controller::acknowledgeConfigurationFailure)
    }

    private fun startProbe(sheet: LhdcProbeViewModel.Sheet) {
        if (probe.sheet !== sheet || sheet.clearing || controller.state().busy) return
        sheet.error = null
        sheet.outcome = null
        controller.beginProbe(sheet.address, { text ->
            if (probe.sheet === sheet) sheet.error = text
        }) {
            if (probe.start(sheet)) controller.refresh()
            else if (probe.sheet === sheet) sheet.error = getString(R.string.probe_start_unavailable)
        }
    }

    private fun clearProbe(sheet: LhdcProbeViewModel.Sheet) {
        val screen = controller.state()
        if (!screen.busy && sheet.address == screen.selectedAddress && screen.probeReport != null &&
            screen.devices.any { it.address == sheet.address }) {
            probe.clear(sheet)
        }
    }

    override fun refreshManagement() {
        retryProfiles()
        management.refresh()
    }

    private fun retryProfiles() {
        if (profileFacts.value.readFailed) ProfileStore(this).facts()
    }

    override fun mode(enabled: Boolean) = controller.setShizukuMode(enabled)
    override fun notification(enabled: Boolean) = notificationControl.setEnabled(enabled)

    override fun enabled(address: String, enabled: Boolean) =
        controller.setAutoRestore(address, enabled, ::submissionCompleted)

    override fun paused(paused: Boolean, complete: (OperationFailure) -> Unit) =
        controller.pauseRestore(paused, complete)

    override fun remove(address: String, revision: Long, complete: (OperationFailure) -> Unit) =
        controller.removeProfile(address, revision, complete)

    override fun batterySettings() {
        val error = BatterySettings.open(this)
        if (error.isNotEmpty()) {
            RestoreTrace.event(this, uiTraceId, "system_ui", "system.battery_settings_unavailable")
            showError(getString(R.string.notice_battery_settings_unavailable), getString(R.string.notice_battery_settings_manual))
        }
    }

    override fun exportLogs() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !diagnostics.requestPicker()) return
        try {
            createLogsDocument.launch(EXPORT_FILENAME.format(LocalDateTime.now()))
        } catch (_: ActivityNotFoundException) {
            diagnostics.pickerUnavailable()
        } catch (_: SecurityException) {
            diagnostics.pickerUnavailable()
        }
    }

    override fun themeSaveFailed() {
        Toast.makeText(this, R.string.settings_theme_save_failed, Toast.LENGTH_LONG).show()
    }

    override fun openProjectLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            showProjectLinkError(url)
        } catch (_: SecurityException) {
            showProjectLinkError(url)
        }
    }

    private fun showProjectLinkError(url: String) =
        showError(getString(R.string.about_link_error_title), getString(R.string.about_link_error_message, url))

    private fun openBluetooth() = openSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))

    override fun onResume() {
        super.onResume()
        controller.refreshAccess()
        controller.refresh()
        RestoreService.requestCheck(this, null, "activity_resumed")
        if (volumeObservation == null) volumeObservation = absoluteVolume.observeInForeground()
        absoluteVolume.check("activity_resumed")
        notificationControl.resume()
        refreshManagement()
        DevicePresence.sync(this)
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        controller.refreshHomeAssociation()
    }

    override fun onPause() {
        resumed = false
        controller.homePaused(returningFromConsent = home.launchedConsent != null)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::controller.isInitialized) return
        if (hasFocus) controller.refreshHomeAssociation() else controller.homeFocusLost()
    }

    override fun onStop() {
        volumeObservation?.close()
        volumeObservation = null
        super.onStop()
    }

    override fun nearby() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            controller.refresh()
            return
        }
        val preferences = getPreferences(MODE_PRIVATE)
        if (preferences.getBoolean("askedBluetooth", false) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.notice_nearby_permission_denied)
                .setMessage(R.string.notice_nearby_permission_manual)
                .setPositiveButton(R.string.notice_open_app_settings) { _, _ ->
                    openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                }
                .setNegativeButton(R.string.notice_cancel, null)
                .show()
        } else {
            preferences.edit { putBoolean("askedBluetooth", true) }
            nearbyPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        finishAssociationUi(requestCode, ConsentResult.activityResult(resultCode))
    }

    private fun openAssociation(address: String, sender: IntentSender, result: (ConsentResult) -> Unit) {
        if (home.launchedConsent != null) {
            result(ConsentResult.LAUNCH_FAILED)
            return
        }
        // Late system results must not match a newer request.
        val code = ASSOCIATION_CODES.incrementAndGet()
        if (code > 65535) {
            result(ConsentResult.LAUNCH_FAILED)
            showError(getString(R.string.notice_association_ui_unavailable), getString(R.string.notice_reopen_app_retry))
            return
        }
        val revision = AssociationPreferences.get(this).pauseRevision(address)
        val target = controller.consentHomeTarget(address)
        home.launchedConsent = HomeViewModel.LaunchedConsent(code, address, revision, affectsHome = target != null)
        associationResult = { receipt, pauseSuperseded ->
            result(receipt)
            if (pauseSuperseded && target != null) controller.recheckHomeAfterSupersededConsent(target)
        }
        try {
            startIntentSenderForResult(sender, code, null, 0, 0, 0)
        } catch (error: IntentSender.SendIntentException) {
            associationFailed(code, error)
        } catch (error: RuntimeException) {
            associationFailed(code, error)
        }
    }

    private fun finishAssociationUi(requestCode: Int, result: ConsentResult) {
        val consent = home.takeConsent(requestCode) ?: return
        val callback = associationResult
        associationResult = null
        val superseded = result == ConsentResult.CANCELLED &&
            !AssociationPreferences.get(this).pauseAfterConsent(consent.address, consent.pauseRevision)
        if (callback != null) callback(result, superseded)
        else controller.restoredHomeConsentReturned(consent.address, result)
    }

    private fun associationFailed(code: Int, error: Exception) {
        RestoreTrace.failure(this, uiTraceId, "system_ui", "system.association_ui_failed", error)
        finishAssociationUi(code, ConsentResult.LAUNCH_FAILED)
        showError(getString(R.string.notice_association_ui_unavailable), getString(R.string.notice_reconnect_retry))
    }

    private fun openSettings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            RestoreTrace.failure(this, uiTraceId, "system_ui", "system.settings_failed", error)
            showError(getString(R.string.notice_system_settings_unavailable), getString(R.string.notice_system_settings_manual))
        }
    }

    private fun showError(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton(R.string.notice_close, null).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        notificationControl.save(outState)
        outState.putString("selectedDevice", controller.state().selectedAddress)
    }

    override fun onDestroy() {
        closed = true
        associationResult = null
        reportClearListener.close()
        settings.close()
        management.close()
        notificationControl.close()
        controller.close()
        super.onDestroy()
    }

    private companion object {
        val EXPORT_FILENAME: DateTimeFormatter = DateTimeFormatter.ofPattern("'Codecobo-logs-'yyyyMMdd-HHmmss'.zip'", Locale.ROOT)
        val ASSOCIATION_CODES = AtomicInteger(1000)
    }
}
