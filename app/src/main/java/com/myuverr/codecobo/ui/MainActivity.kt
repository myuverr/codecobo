// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothCodecConfig
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.LiveData
import androidx.lifecycle.ViewModelProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.CodecController
import com.myuverr.codecobo.controller.LhdcProbeViewModel
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.ScreenState.OperationFailure
import com.myuverr.codecobo.platform.AbsoluteVolumeControl
import com.myuverr.codecobo.platform.BatterySettings
import com.myuverr.codecobo.platform.DevicePresence
import com.myuverr.codecobo.platform.OppEarbudControl
import com.myuverr.codecobo.platform.ProfileObservation
import com.myuverr.codecobo.platform.ProfileStore
import com.myuverr.codecobo.platform.RestoreService
import com.myuverr.codecobo.platform.RestoreTrace
import com.myuverr.codecobo.platform.VendorMode
import com.myuverr.codecobo.platform.VendorModeControl
import com.myuverr.codecobo.platform.VendorModeStore
import com.myuverr.codecobo.ui.home.HomeSubmission
import com.myuverr.codecobo.ui.home.HomeViewModel
import com.myuverr.codecobo.ui.management.ManagementSnapshot
import com.myuverr.codecobo.ui.management.ManagementLoader
import com.myuverr.codecobo.ui.management.ManagementReader
import com.myuverr.codecobo.ui.settings.VendorProbe
import com.myuverr.codecobo.ui.theme.prepareWindowTheme
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class MainActivity : ComponentActivity(), LibraryPanel.Actions, SettingsPanel.Actions {
    private val uiTraceId = RestoreTrace.id()
    // AndroidX eagerly restores the old handle; a new field key cannot bypass an incompatible HomeEditor.
    private val home by lazy { ViewModelProvider(this)["codecobo.home.v3", HomeViewModel::class] }
    private val probe by lazy { ViewModelProvider(this)[LhdcProbeViewModel::class] }
    private lateinit var library: LibraryPanel
    private lateinit var settings: SettingsPanel
    private lateinit var controller: CodecController
    private lateinit var reportClearListener: AutoCloseable
    private lateinit var management: ManagementLoader
    private val managementSnapshot = ManagementSnapshot()
    private lateinit var notificationControl: StatusNotificationControl
    private val absoluteVolume by lazy { AbsoluteVolumeControl.get(this) }
    private var volumeObservation: AutoCloseable? = null
    private val nearbyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        controller.refresh()
        RestoreService.requestCheck(this, null, "nearby_permission_returned")
        absoluteVolume.check("nearby_permission_returned")
        management.refresh()
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationControl.permissionResult()
        controller.refresh()
    }
    private lateinit var profileFacts: StateFlow<ProfileObservation>
    private lateinit var vendorModes: VendorModeStore
    private lateinit var vendorModeFacts: LiveData<VendorModeStore.Facts>
    private val mainHandler = Handler(Looper.getMainLooper())
    private val vendorProbeRunning = AtomicBoolean(false)
    private var associationCode = 0
    private var closed = false
    private var lastAccessMode: ScreenState.AccessMode? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prepareWindowTheme(this)
        RestoreTrace.event(this, uiTraceId, "activity", "activity.created", "")
        profileFacts = ProfileStore(this).facts()
        vendorModes = VendorModeStore(this)
        vendorModeFacts = vendorModes.facts()
        vendorModeFacts.observe(this) { if (!closed) render(controller.state()) }
        library = LibraryPanel(this, this, profileFacts)
        settings = SettingsPanel(this, this, profileFacts)
        home.attachController()
        controller = CodecController(this, savedInstanceState?.getString("selectedDevice"), ::render)
        reportClearListener = LhdcProbeViewModel.observeClears(controller::probeReportCleared)
        management = ManagementLoader(ManagementReader(this)) { data ->
            managementSnapshot.publish(data)
        }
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
                home, probe, library, settings, managementSnapshot,
                refreshManagement = ::refreshManagement,
                onSelectDevice = controller::select,
                onSubmit = ::submit,
                onOpenBluetooth = ::openBluetooth,
                onOpenProbe = ::openProbe,
                onStartProbe = ::startProbe,
                onClearProbe = ::clearProbe,
                onDismissProbeIntro = controller::dismissProbeIntro,
                onAcknowledgeConfigurationFailure = controller::acknowledgeConfigurationFailure,
                onNearby = ::nearby,
                onVendorMode = ::vendorMode,
            )
        }
        render(controller.state())
        if (savedInstanceState == null && !getPreferences(MODE_PRIVATE).getBoolean("askedBluetooth", false)) nearby()
    }

    private fun render(state: ScreenState) {
        if (closed) return
        probe.reconcileSelection(state, controller.deviceListKnown)
        home.updateSources(state, devicesKnown = controller.deviceListKnown, facts = profileFacts.value.facts,
            vendorModes = vendorModeFacts.value)
        library.render(state, controller.deviceListKnown)
        settings.render(state)
        if (::notificationControl.isInitialized) settings.renderNotification(notificationControl.state())
        val accessMode = state.accessMode
        if (accessMode == ScreenState.AccessMode.AUTHORIZATION_FAILED && accessMode != lastAccessMode) {
            Toast.makeText(this, R.string.notice_access_denied_fallback, Toast.LENGTH_LONG).show()
        }
        lastAccessMode = accessMode
    }

    private fun submit(submission: HomeSubmission) = when (submission) {
        HomeSubmission.Prepare -> controller.prepareEdit(::openAssociation, ::submissionCompleted)
        is HomeSubmission.DisableRestore -> enabled(submission.address, false)
        is HomeSubmission.Submit -> controller.submit(submission.request, submission.intent, submission.explicitLhdcEdit, submission.probeSource,
            ::openAssociation, ::submissionCompleted)
    }

    private fun submissionCompleted(text: String) {
        if (closed) return
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        management.refresh()
    }

    private fun openProbe(address: String) {
        val screen = controller.state()
        if (screen.busy || !screen.canDiscoverProbe(address)) return
        probe.open(address)
        screen.submissionFeedback?.let(controller::acknowledgeConfigurationFailure)
    }

    private fun startProbe(sheet: LhdcProbeViewModel.Sheet) {
        if (probe.sheet !== sheet || sheet.clearing || controller.state().busy) return
        sheet.error = null
        sheet.outcome = null
        controller.beginProbe(sheet.address, ::openAssociation, { text ->
            if (probe.sheet === sheet) sheet.error = text
        }) {
            if (probe.start(sheet)) {
                controller.refresh()
                val covered = vendorModes.markCovered(sheet.address, vendorCombination(sheet.address) ?: 0)
                if (covered >= VENDOR_COMBINATIONS) {
                    Toast.makeText(this, R.string.vendor_combinations_complete, Toast.LENGTH_LONG).show()
                }
            }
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
        if (profileFacts.value.readFailed) ProfileStore(this).facts()
        management.refresh()
    }
    override fun mode(enabled: Boolean) = controller.setShizukuMode(enabled)
    override fun notification(enabled: Boolean) = notificationControl.setEnabled(enabled)

    override fun enabled(address: String, enabled: Boolean) =
        controller.setAutoRestore(address, enabled, ::openAssociation, ::submissionCompleted)

    override fun paused(paused: Boolean, complete: (OperationFailure) -> Unit) =
        controller.pauseRestore(paused, complete)

    override fun bootAutoStart(enabled: Boolean) {
        VendorModeStore(this).setBootAutoStart(enabled)
        management.refresh()
    }

    override fun remove(address: String, revision: Long, complete: (OperationFailure) -> Unit) =
        controller.removeProfile(address, revision, complete)

    override fun batterySettings() {
        val error = BatterySettings.open(this)
        if (error.isNotEmpty()) {
            RestoreTrace.event(this, uiTraceId, "system_ui", "system.battery_settings_failed", "reason=system_ui_unavailable")
            showError(getString(R.string.notice_battery_settings_unavailable), getString(R.string.notice_battery_settings_manual))
        }
    }

    override fun clearDiagnostics() {
        RestoreTrace.clear(this)
        management.refresh()
    }

    private fun vendorMode(mode: VendorMode, enabled: Boolean) {
        val screen = controller.state()
        val address = screen.selectedAddress ?: return
        if (screen.busy) return
        if (!vendorProbeRunning.compareAndSet(false, true)) {
            Toast.makeText(this, R.string.vendor_probe_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val observation = screen.snapshot?.let { VendorModeControl.Observation(it.actual, it.capabilities) }
        home.vendorBusy(mode, true)
        Thread({
            val id = RestoreTrace.id()
            val outcome = try {
                VendorModeControl(this).apply(address, mode, enabled, observation) { changed, restore ->
                    controller.applyLowLatency(address, changed, restore)
                }
            } catch (error: RuntimeException) {
                RestoreTrace.failure(this, id, "vendor", "vendor.mode_failed", error)
                VendorModeControl.Outcome(false, listOf("apply_failed exception=" + error.javaClass.name))
            }
            for (line in outcome.lines) {
                RestoreTrace.event(this, id, "vendor", "vendor." + mode.name.lowercase(), line)
            }
            // The switch only turns over once the earbuds report the state that was requested.
            val effective = when {
                mode == VendorMode.LOW_LATENCY -> outcome.ok && latencyEffective(enabled, id)
                else -> outcome.ok && hiresEffective(enabled, id)
            }
            if (effective) vendorModes.set(address, mode, enabled)
            if (mode == VendorMode.LOW_LATENCY) {
                // The exported state is kept so two system switch positions can be compared.
                vendorModes.recordSnapshot(address, outcome.lines.filterNot {
                    it.startsWith("low_latency requested=") || it.startsWith("The system switch")
                })
            }
            vendorProbeRunning.set(false)
            runOnUiThread {
                if (!closed) {
                    home.vendorBusy(mode, false)
                    // Only a failure needs attention; a switch that applied should stay quiet.
                    if (!effective) {
                        Toast.makeText(this, R.string.vendor_probe_failed, Toast.LENGTH_LONG).show()
                    }
                    management.refresh()
                    controller.refresh()
                    // Each switch position changes the hardware's reachable levels, so probe the
                    // combination that is now active until all four are recorded for this device.
                    val combination = vendorCombination(address)
                    val covered = vendorModes.coveredModes(address)
                    if (combination != null && combination !in covered) {
                        if (controller.state().canDiscoverProbe(address)) {
                            // Open the filter so the new combination can be tested, but do not start it:
                            // an automatic test rewrites the codec while the user is still switching.
                            openProbe(address)
                        } else if (combination == VENDOR_COMBINATION_BOTH) {
                            Toast.makeText(this, R.string.vendor_combo_unsupported, Toast.LENGTH_LONG).show()
                        }
                    }
                    // A vendor change makes the earbuds renegotiate; read again while they settle.
                    for (delay in REFRESH_DELAYS) mainHandler.postDelayed({
                        if (!closed) {
                            controller.refresh()
                            management.refresh()
                        }
                    }, delay)
                }
            }
        }, "vendor-mode").start()
    }

    /** The four switch positions of a device: bit 0 is Hi-Res, bit 1 is low latency. */
    private fun vendorCombination(address: String?): Int? {
        val address = address ?: return null
        val facts = vendorModeFacts.value ?: return null
        val hires = facts.enabled(address, VendorMode.HI_RES)
        val latency = facts.enabled(address, VendorMode.LOW_LATENCY)
        return (if (hires) 1 else 0) or (if (latency) 2 else 0)
    }

    /** Reads until the earbuds report the low-latency word the switch implies, or the window closes. */
    private fun latencyEffective(enabled: Boolean, id: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + HIRES_VERIFY_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(HIRES_VERIFY_STEP_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            controller.refresh()
            val observed = controller.state().snapshot?.actual?.specific?.three?.and(1L) == 1L
            if (observed == enabled) {
                RestoreTrace.event(this, id, "vendor", "vendor.low_latency_effective", "observed=$observed")
                return true
            }
        }
        RestoreTrace.event(this, id, "vendor", "vendor.low_latency_effective", "window_closed")
        return false
    }

    /** Reads until the earbuds report the sample-rate set the switch implies, or the window closes. */
    private fun hiresEffective(enabled: Boolean, id: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + HIRES_VERIFY_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(HIRES_VERIFY_STEP_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            controller.refresh()
            val capabilities = controller.state().snapshot?.capabilities.orEmpty()
            val observed = capabilities.any {
                it.sampleRateMask and BluetoothCodecConfig.SAMPLE_RATE_96000 != 0
            }
            if (observed == enabled) {
                RestoreTrace.event(this, id, "vendor", "vendor.hires_effective", "observed=$observed")
                return true
            }
        }
        RestoreTrace.event(this, id, "vendor", "vendor.hires_effective", "window_closed")
        return false
    }

    override fun vendorProbe(probe: VendorProbe) {
        val address = controller.state().selectedAddress ?: return
        if (!vendorProbeRunning.compareAndSet(false, true)) {
            Toast.makeText(this, R.string.vendor_probe_busy, Toast.LENGTH_SHORT).show()
            return
        }
        Thread({
            val id = RestoreTrace.id()
            val report = if (probe == VendorProbe.LOW_LATENCY_DIFF) {
                OppEarbudControl.Report(true, vendorModes.diff(address))
            } else try {
                val control = OppEarbudControl(this)
                when (probe) {
                    VendorProbe.HI_RES_ON -> control.setHiRes(address, true)
                    VendorProbe.HI_RES_OFF -> control.setHiRes(address, false)
                    VendorProbe.HI_RES_READ -> control.readHiRes(address)
                    VendorProbe.LOW_LATENCY_DIFF -> error("handled above")
                }
            } catch (error: RuntimeException) {
                RestoreTrace.failure(this, id, "vendor", "oppo.probe_failed", error)
                OppEarbudControl.Report(false, listOf("probe_failed exception=" + error.javaClass.name))
            }
            for (line in report.lines) {
                RestoreTrace.event(this, id, "vendor", "oppo." + probe.name.lowercase(), line)
            }
            vendorProbeRunning.set(false)
            runOnUiThread {
                if (!closed) {
                    Toast.makeText(this, if (report.ok) R.string.vendor_probe_done else R.string.vendor_probe_failed,
                        Toast.LENGTH_LONG).show()
                    management.refresh()
                }
            }
        }, "vendor-probe").start()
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

    override fun copy(title: String, text: String) {
        val clip = ClipData.newPlainText(title, text)
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    private fun openBluetooth() = openSettings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))

    override fun onResume() {
        super.onResume()
        RestoreTrace.event(this, uiTraceId, "activity", "activity.resumed", "")
        controller.refresh()
        RestoreService.requestCheck(this, null, "activity_resumed")
        if (volumeObservation == null) volumeObservation = absoluteVolume.observeInForeground()
        absoluteVolume.check("activity_resumed")
        notificationControl.resume()
        management.refresh()
        DevicePresence.sync(this)
    }

    override fun onPause() {
        RestoreTrace.event(this, uiTraceId, "activity", "activity.paused", "")
        super.onPause()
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
        if (associationCode != 0 && requestCode == associationCode) {
            associationCode = 0
            controller.associationActivityResult(resultCode == RESULT_OK)
        }
    }

    private fun openAssociation(sender: IntentSender) {
        // Late system results must not match a newer request.
        associationCode = ASSOCIATION_CODES.incrementAndGet()
        if (associationCode > 65535) {
            associationCode = 0
            controller.associationActivityResult(false)
            showError(getString(R.string.notice_association_ui_unavailable), getString(R.string.notice_reopen_app_retry))
            return
        }
        try {
            startIntentSenderForResult(sender, associationCode, null, 0, 0, 0)
        } catch (error: IntentSender.SendIntentException) {
            associationFailed(error)
        } catch (error: RuntimeException) {
            associationFailed(error)
        }
    }

    private fun associationFailed(error: Exception) {
        associationCode = 0
        controller.associationActivityResult(false)
        RestoreTrace.failure(this, uiTraceId, "system_ui", "system.association_ui_failed", error)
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
        mainHandler.removeCallbacksAndMessages(null)
        reportClearListener.close()
        settings.close()
        management.close()
        notificationControl.close()
        controller.close()
        super.onDestroy()
    }

    private companion object {
        val ASSOCIATION_CODES = AtomicInteger(1000)
        val REFRESH_DELAYS = listOf(2_000L, 6_000L, 15_000L)
        const val HIRES_VERIFY_MS = 15_000L
        const val HIRES_VERIFY_STEP_MS = 700L
        const val VENDOR_COMBINATIONS = 4
        const val VENDOR_COMBINATION_BOTH = 3
    }
}
