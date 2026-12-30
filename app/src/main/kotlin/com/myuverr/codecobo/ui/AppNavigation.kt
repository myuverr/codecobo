// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui

import android.widget.Toast
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.LhdcProbeViewModel
import com.myuverr.codecobo.controller.ProbeReportOutcome
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.ui.components.FloatingOverlayState
import com.myuverr.codecobo.ui.home.EditSavedResult
import com.myuverr.codecobo.ui.home.HomeActions
import com.myuverr.codecobo.ui.home.HomeScreen
import com.myuverr.codecobo.ui.home.HomeSubmission
import com.myuverr.codecobo.ui.home.HomeViewModel
import com.myuverr.codecobo.ui.home.LhdcProbeSheet
import com.myuverr.codecobo.ui.home.SubmitTarget
import com.myuverr.codecobo.ui.home.probeRestoreWarning
import com.myuverr.codecobo.ui.library.DeviceKey
import com.myuverr.codecobo.ui.management.ManagementLoader
import com.myuverr.codecobo.ui.settings.AssetTextScreen
import com.myuverr.codecobo.ui.settings.LicenseDocumentKey
import com.myuverr.codecobo.ui.settings.SettingsRoute
import com.myuverr.codecobo.ui.settings.licenseDocument
import com.myuverr.codecobo.ui.theme.CodecTheme
import kotlinx.serialization.Serializable

@Serializable
internal data object MainTabs : NavKey

/**
 * The capsule's spatial spring, critically damped so a slide that starts from rest cannot overshoot,
 * with a thousandth-of-a-page threshold so the strip lands flush. A slide retargeted mid-flight
 * keeps its velocity and may briefly run past its target; only the two ends are clamped.
 * [MotionScheme.fastSpatialSpec] is typed as a plain spec, hence the cast to read its stiffness.
 */
internal val MotionScheme.slideSpec: SpringSpec<Float>
    get() = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = (fastSpatialSpec<Float>() as SpringSpec<Float>).stiffness,
        visibilityThreshold = 0.001f,
    )

@Composable
internal fun AppNavigation(
    home: HomeViewModel,
    probe: LhdcProbeViewModel,
    library: LibraryPanel,
    settings: SettingsPanel,
    management: ManagementLoader,
    refreshManagement: () -> Unit,
    onSelectDevice: (String) -> Unit,
    onHomeVisibility: (() -> Boolean) -> Unit,
    onHomeOccluded: () -> Unit,
    onAssociateDevice: (String) -> Unit,
    onReloadAudioOptions: (String) -> Unit,
    onRetryBluetooth: () -> Unit,
    onRetryProfiles: () -> Unit,
    onSubmit: (HomeSubmission) -> Unit,
    onOpenBluetooth: () -> Unit,
    onOpenProbe: (String) -> Unit,
    onStartProbe: (LhdcProbeViewModel.Sheet) -> Unit,
    onClearProbe: (LhdcProbeViewModel.Sheet) -> Unit,
    onDismissProbeIntro: (String) -> Unit,
    onAcknowledgeConfigurationFailure: (SubmissionFeedback) -> Boolean,
    onNearby: () -> Unit,
) {
    val backStack = rememberNavBackStack(MainTabs)
    var selectedTab by rememberSaveable { mutableStateOf(TopLevelPage.CONTROL) }
    var choosingDevice by rememberSaveable { mutableStateOf(false) }
    val currentRoute = backStack.last()
    val showingTabs = currentRoute == MainTabs
    val showingHome = showingTabs && selectedTab == TopLevelPage.CONTROL
    val showingLibrary = showingTabs && selectedTab == TopLevelPage.HEADPHONES
    val overlay = remember { FloatingOverlayState() }
    LaunchedEffect(backStack, probe, onHomeVisibility) {
        // Read live state again when Android provides a sender, not just on recomposition.
        val exposed = {
            backStack.last() == MainTabs && selectedTab == TopLevelPage.CONTROL && !choosingDevice && probe.sheet == null
        }
        snapshotFlow(exposed).collect { onHomeVisibility(exposed) }
    }

    fun openDeviceAccess(from: NavKey) {
        if (backStack.last() == from) {
            onHomeOccluded()
            backStack.add(SettingsRoute.ACCESS_WITH_MODE)
        }
    }

    val homeActions = remember(home, backStack, onSelectDevice, onAssociateDevice, onReloadAudioOptions, onOpenBluetooth,
        onOpenProbe, onDismissProbeIntro, onHomeOccluded, onRetryBluetooth, onRetryProfiles) {
        HomeActions(
            onDeviceSelected = { address -> if (home.selectDevice(address)) onSelectDevice(address) },
            onAssociateDevice = onAssociateDevice,
            onRetryReads = { address -> home.retryReads(address, onReloadAudioOptions, onRetryProfiles) },
            onRetryBluetooth = onRetryBluetooth,
            onCodecSelected = home::selectCodec,
            onParameterSelected = home::selectParameter,
            onOpenBluetooth = onOpenBluetooth,
            onOpenSettings = {
                onHomeOccluded()
                selectedTab = TopLevelPage.SETTINGS
                backStack.add(SettingsRoute.ACCESS)
            },
            onOpenDeviceAccess = { openDeviceAccess(MainTabs) },
            onRestoreChanged = home::setRestore,
            onOpenProbe = onOpenProbe,
            onDismissProbeIntro = onDismissProbeIntro,
        )
    }

    fun goBack() {
        // Two back events can arrive before NavDisplay observes that the root is active.
        if (backStack.size == 1) return
        if (backStack.last() is DeviceKey) library.clearFeedback()
        backStack.removeAt(backStack.lastIndex)
    }

    fun popDevice(device: DeviceKey): Boolean {
        if (backStack.last() != device) return false
        goBack()
        return true
    }

    val activeSection = if (currentRoute is DeviceKey) TopLevelPage.HEADPHONES else selectedTab
    LaunchedEffect(activeSection) {
        if (activeSection == TopLevelPage.SETTINGS) settings.refreshLanguageFacts()
        if (activeSection != TopLevelPage.CONTROL) refreshManagement()
    }

    val settingsPage: @Composable (SettingsRoute) -> Unit = { route ->
        settings.Content(
            route,
            management.data,
            isActive = { backStack.last() == route },
            onBack = ::goBack,
            onNavigate = { backStack.add(it) },
            onOpenRecord = { address, id -> backStack.add(DeviceKey(address, id)) },
            onOpenLicense = { backStack.add(LicenseDocumentKey(it.file)) },
        )
    }

    CodecTheme(navigationOverlay = overlay.takeIf { showingTabs }) {
        val tabPosition = animateFloatAsState(
            selectedTab.ordinal.toFloat(),
            animationSpec = if (showingTabs) MaterialTheme.motionScheme.slideSpec else snap(),
            label = "tab-strip-position",
        )

        val outerInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
        Box(Modifier.fillMaxSize().windowInsetsPadding(outerInsets)) {
            val entries = rememberDecoratedNavEntries(
                backStack,
                listOf(rememberSaveableStateHolderNavEntryDecorator()),
                entryProvider {
                    entry(MainTabs) {
                        val homeState = home.state
                        Box(Modifier.fillMaxSize()) {
                            TopLevelTrack(selectedTab.takeIf { showingTabs }, tabPosition) { page ->
                                when (page) {
                                    TopLevelPage.CONTROL -> HomeScreen(homeState, homeActions, active = showingHome,
                                        choosingDevice = choosingDevice, onChoosingDevice = {
                                            if (it) onHomeOccluded()
                                            choosingDevice = it
                                        })
                                    TopLevelPage.HEADPHONES -> library.Root(
                                        management.data, active = showingLibrary,
                                    ) { backStack.add(it) }
                                    TopLevelPage.SETTINGS -> settingsPage(SettingsRoute.ROOT)
                                }
                            }
                            if (showingTabs) {
                                val showAction = selectedTab == TopLevelPage.CONTROL && homeState.showsSubmit
                                AppNavigationBar(
                                    selected = selectedTab,
                                    showAction = showAction,
                                    action = {
                                        // A device switch must not re-ink the incoming device's receipt.
                                        key(homeState.selectedAddress, homeState.editor.deviceAddress) {
                                            SubmitTarget(homeState, { home.submission(homeState)?.let(onSubmit) }, showAction)
                                        }
                                    },
                                    modifier = Modifier.align(Alignment.BottomCenter)
                                        .padding(start = 20.dp, end = 20.dp, bottom = 12.dp)
                                        .onSizeChanged { overlay.navigationMeasured(it.height) },
                                    onSelected = {
                                        if (probe.sheet == null) {
                                            if (it != TopLevelPage.CONTROL) onHomeOccluded()
                                            if (selectedTab == TopLevelPage.HEADPHONES && it != selectedTab)
                                                library.clearFeedback()
                                            selectedTab = it
                                        }
                                    },
                                )
                            }
                        }
                    }
                    entry<DeviceKey> { device ->
                        library.Details(
                            device, management.data, active = currentRoute == device,
                            onBack = { popDevice(device) },
                            returnToLibrary = {
                                popDevice(device) && backStack.last() == MainTabs && selectedTab == TopLevelPage.HEADPHONES
                            },
                            onOpenAccess = { openDeviceAccess(device) },
                        ) edit@{ address ->
                            if (backStack.last() != device) return@edit
                            when (val result = home.editSaved(address)) {
                                is EditSavedResult.OpenHome -> {
                                    library.clearFeedback()
                                    result.deviceToSelect?.let(onSelectDevice)
                                    selectedTab = TopLevelPage.CONTROL
                                    backStack.subList(1, backStack.size).clear()
                                }
                                EditSavedResult.Disconnected -> library.showConnectionChanged()
                                EditSavedResult.Ignored -> Unit
                            }
                        }
                    }
                    entry<SettingsRoute> { settingsPage(it) }
                    entry<LicenseDocumentKey> { license ->
                        val document = licenseDocument(license.file)
                        AssetTextScreen(document.assetPath, document.title, ::goBack)
                    }
                },
            )
            ChildNavigationDisplay(entries, ::goBack, Modifier.fillMaxSize().clipToBounds())
            val homeState = home.state
            val screen = homeState.screen
            val sheet = probe.sheet?.takeIf { it.address == screen?.selectedAddress }
            val context = LocalContext.current
            val failure = homeState.configurationFailure.takeIf { showingHome && sheet == null }
            LaunchedEffect(failure) {
                if (failure != null && onAcknowledgeConfigurationFailure(failure)) {
                    Toast.makeText(context, R.string.configuration_not_achieved, Toast.LENGTH_LONG).show()
                }
            }
            if (sheet != null && screen != null) {
                val outcome = sheet.outcome.takeUnless { screen.probeInProgress }
                val restoreWarning = outcome?.probeRestoreWarning()
                val updated = outcome?.report == ProbeReportOutcome.PUBLISHED && restoreWarning == null
                if (showingHome) key(sheet) {
                    LhdcProbeSheet(
                        readiness = screen.probeReadiness(sheet.address),
                        running = probe.running,
                        authorizing = screen.probeAuthorizing,
                        readingBack = screen.probeInProgress && probe.running == null,
                        clearing = sheet.clearing,
                        updated = updated,
                        status = homeState.parameters.lhdcFilterStatus,
                        hasReport = homeState.probeReport != null,
                        error = sheet.error,
                        outcome = outcome,
                        canDismiss = {
                            // Gestures can end before Compose has applied the new modal properties.
                            val latestScreen = home.state.screen
                            probe.sheet === sheet && probe.running == null &&
                                latestScreen?.probeAuthorizing != true &&
                                latestScreen?.probeInProgress != true && !sheet.clearing
                        },
                        onStart = { onStartProbe(sheet) },
                        onClear = { onClearProbe(sheet) },
                        onNearby = onNearby,
                        onAccess = { backStack.add(SettingsRoute.ACCESS) },
                        onCancel = probe::cancel,
                        onDismiss = { probe.closeSheet(sheet) },
                        onUpdated = {
                            if (probe.closeSheet(sheet)) Toast.makeText(context, R.string.probe_updated, Toast.LENGTH_SHORT).show()
                        },
                    )
                } else if (restoreWarning != null || updated) {
                    LaunchedEffect(sheet, outcome) {
                        if (probe.closeSheet(sheet)) {
                            Toast.makeText(context, restoreWarning ?: R.string.probe_updated, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }
}
