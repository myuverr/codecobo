// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import android.content.Context
import android.content.IntentSender
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.edit
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.ScreenState.AccessMode
import com.myuverr.codecobo.controller.ScreenState.OperationFailure
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.LhdcProbeReport
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.core.ManualSubmission
import com.myuverr.codecobo.core.OperationGate
import com.myuverr.codecobo.core.AssociationFlow
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate
import com.myuverr.codecobo.core.WriteArbiter
import com.myuverr.codecobo.platform.BluetoothRepository
import com.myuverr.codecobo.platform.BluetoothRuntime
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.platform.CompanionAssociations
import com.myuverr.codecobo.platform.DevicePresence
import com.myuverr.codecobo.platform.LhdcProbeReportStore
import com.myuverr.codecobo.platform.ProfileStore
import com.myuverr.codecobo.platform.RestoreService
import com.myuverr.codecobo.platform.ShizukuBridge
import java.util.concurrent.Executors
import java.util.function.Consumer

/** Owns connection and operation state on the main thread and Bluetooth work on a single worker. */
internal class CodecController(
    context: Context,
    restoredAddress: String?,
    private val listener: (ScreenState) -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val operations = OperationGate()
    private val reads = OperationGate()
    private val profileJobs = OperationGate()
    private val app = context.applicationContext
    private val preferences = context.getSharedPreferences("mode", Context.MODE_PRIVATE)
    private val profiles = ProfileStore(context)
    private val associations = CompanionAssociations(context)
    private val bluetoothLease = BluetoothRuntime.acquire(context, ::onBluetoothChanged)
    private val bluetooth = bluetoothLease.repository()
    private val shizuku = ShizukuBridge(context, ::onShizukuChanged)
    @Volatile private var saving: SaveTransaction? = null
    @Volatile private var closed = false
    private var devices = emptyList<BluetoothRepository.DeviceInfo>()
    private var selected = restoredAddress
    private var snapshot: BluetoothRepository.Snapshot? = null
    private var probeAssociated = false
    private var reportRead: ReportRead? = null
    private val probePreferences by lazy { app.getSharedPreferences("lhdc_probe_ui", Context.MODE_PRIVATE) }
    private var probeReadingBack = false
    private val probeBusy get() = probeReadingBack || WriteArbiter.SHARED.probing()
    private var accessMode = if (preferences.getBoolean(ShizukuModeKey, false) && shizuku.ready())
        AccessMode.SHIZUKU else AccessMode.SYSTEM
    private var operationFailure = OperationFailure.NONE
    private var retainOutcome = false
    private var profileChanging = false
    private var submissionFeedback: SubmissionFeedback? = null
    private var editorRevision = 0L
    private var messageId = R.string.controller_reading
    private var detail = ""

    var deviceListKnown = false
        private set

    init {
        preferences.edit { putBoolean(ShizukuModeKey, accessMode.requested) }
    }

    private fun onBluetoothChanged() {
        if (closed) return
        val transaction = saving
        if (transaction != null && transaction.connectionBound &&
            bluetooth.connectionGeneration != transaction.connectionGeneration) {
            failSave(transaction, R.string.controller_connection_changed, "")
        }
        if (saving == null) refresh()
    }

    private fun onShizukuChanged() {
        if (closed) return
        if (accessMode == AccessMode.SHIZUKU && !shizuku.ready()) failAuthorization(shizuku.status())
        else emit()
    }

    fun state() = ScreenState(
        devices, selected, snapshot, saving != null || accessMode == AccessMode.AUTHORIZING || profileChanging || probeBusy,
        bluetooth.hasPermission(), accessMode, shizuku.ready(), messageId, operationFailure, detail,
        editorRevision, saving?.let { it.connectionBound && !it.authorizingProbe } == true,
        submissionFeedback, probeBusy, probeAssociated, reportRead?.takeIf { it.address == selected }?.report,
        probeIntroDismissed = selected?.let { probePreferences.getBoolean(it, false) } == true,
        probeAuthorizing = saving?.authorizingProbe == true,
    )

    private fun emit() {
        if (!closed) listener(state())
    }

    private fun clearWait(transaction: SaveTransaction) {
        transaction.waitingSystem = false
        transaction.timeout?.let(main::removeCallbacks)
        transaction.timeout = null
    }

    private fun releaseSave() {
        val transaction = saving
        saving = null
        if (transaction != null) {
            clearWait(transaction)
            transaction.clearCallbacks()
            transaction.lease?.close()
        }
    }

    private fun invalidateSave() {
        submissionFeedback = null
        operations.invalidate()
        if (saving?.writeStarted == true) {
            editorRevision++
            snapshot = null
        }
        releaseSave()
    }

    fun select(address: String) {
        if (probeBusy || selected == address) return
        invalidateSave()
        reads.invalidate()
        selected = address
        snapshot = null
        probeAssociated = false
        retainOutcome = false
        refresh()
    }

    fun setShizukuMode(enabled: Boolean) {
        if (closed || probeBusy || enabled && accessMode.requested &&
            (accessMode == AccessMode.AUTHORIZING || shizuku.ready())) return
        invalidateSave()
        reads.invalidate()
        cancelProfileWork()
        WriteArbiter.SHARED.cancelAutomatic()
        shizuku.cancelPermissionRequest()
        preferences.edit { putBoolean(ShizukuModeKey, false) }
        accessMode = if (enabled) AccessMode.AUTHORIZING else AccessMode.SYSTEM
        operationFailure = OperationFailure.NONE
        detail = ""
        retainOutcome = false
        if (!enabled) {
            shizuku.releaseService()
            messageId = R.string.controller_system_mode_selected
            emit()
            refresh()
            return
        }
        messageId = R.string.controller_authorizing
        emit()
        shizuku.requestPermission { granted ->
            if (closed || accessMode != AccessMode.AUTHORIZING) return@requestPermission
            if (!granted || !shizuku.ready()) {
                failAuthorization(shizuku.permissionError())
                return@requestPermission
            }
            accessMode = AccessMode.SHIZUKU
            preferences.edit { putBoolean(ShizukuModeKey, true) }
            messageId = R.string.controller_authorized
            detail = "Bluetooth reads and writes still run in the app"
            emit()
            refresh()
        }
    }

    private fun failAuthorization(reason: String) {
        invalidateSave()
        reads.invalidate()
        cancelProfileWork()
        accessMode = AccessMode.AUTHORIZATION_FAILED
        operationFailure = OperationFailure.NONE
        shizuku.cancelPermissionRequest()
        shizuku.releaseService()
        preferences.edit { putBoolean(ShizukuModeKey, false) }
        retainOutcome = true
        messageId = R.string.controller_authorization_failed
        detail = reason.ifEmpty { shizuku.status() } + "\nFell back to system access"
        emit()
    }

    /** Applies the low-latency configuration behind a device-side switch; not for the main thread. */
    @Throws(Exception::class)
    fun applyLowLatency(address: String, enabled: Boolean, restore: CodecState?): CodecState? =
        bluetooth.applyLowLatency(address, enabled, restore)

    fun refresh() {
        if (closed) return
        val arbiter = WriteArbiter.SHARED
        if (arbiter.probing()) {
            reads.invalidate()
            if (!probeReadingBack) {
                probeReadingBack = true
                emit()
            }
            return
        }
        if (saving != null || accessMode == AccessMode.AUTHORIZING || profileChanging) return
        bluetooth.bind()
        val probeVersion = arbiter.probeVersion()
        val token = reads.issue()
        val requested = selected
        val previousReport = reportRead
        worker.execute {
            if (!reads.isCurrent(token) || probeVersion != arbiter.probeVersion()) return@execute
            val connection = bluetooth.connectionGeneration
            val result = readConnection(requested) { probeVersion == arbiter.probeVersion() }
            val report = readProbeReport(result, probeVersion, previousReport)
            main.post {
                if (closed || !reads.isCurrent(token) || connection != bluetooth.connectionGeneration ||
                    probeVersion != arbiter.probeVersion()) return@post
                // Unfreeze the editor with the same readback that supplies its new options.
                reportRead = report
                probeReadingBack = false
                showConnection(result)
            }
        }
    }

    private data class ReportRead(val address: String, val version: Long, val report: LhdcProbeReport?)

    private fun readProbeReport(result: ConnectionRead, version: Long, previous: ReportRead?): ReportRead? {
        val address = result.address ?: return null
        val cached = previous?.takeIf { it.address == address }
        if (cached?.version == version || result.snapshot?.capabilities.orEmpty().none { it.lhdcBitrateCodec != null }) {
            return cached
        }
        return try {
            ReportRead(address, version, LhdcProbeReportStore.get(app).find(address))
        } catch (_: RuntimeException) {
            cached
        }
    }

    private data class ConnectionRead(
        val devicesKnown: Boolean,
        val devices: List<BluetoothRepository.DeviceInfo>,
        val address: String?,
        val snapshot: BluetoothRepository.Snapshot?,
        val error: String,
        val probeAssociated: Boolean,
    )

    private fun readConnection(requested: String?, learnTag: () -> Boolean): ConnectionRead {
        var known = false
        var found = emptyList<BluetoothRepository.DeviceInfo>()
        var address: String? = null
        var value: BluetoothRepository.Snapshot? = null
        val error = try {
            // A disabled radio is conclusive; a missing proxy or permission is not.
            known = bluetooth.hasPermission() && !bluetooth.enabled()
            found = bluetooth.devices()
            known = true
            address = found.firstOrNull { it.address == requested }?.address
                ?: (found.firstOrNull { it.active } ?: found.singleOrNull())?.address
            if (address != null) value = bluetooth.readForDisplay(address, learnTag)
            ""
        } catch (error: Exception) {
            describe(error)
        } catch (error: LinkageError) {
            describe(error)
        }
        val candidates = value?.takeUnless { it.lastKnown }?.capabilities.orEmpty()
        val associated = if (address != null && candidates.any { it.lhdcBitrateCodec != null }) {
            try {
                associations.associated(address)
            } catch (_: RuntimeException) {
                false
            } catch (_: LinkageError) {
                false
            }
        } else false
        return ConnectionRead(known, found, address, value, error, associated)
    }

    private fun showConnection(result: ConnectionRead) {
        val authorizationFailed = accessMode == AccessMode.AUTHORIZATION_FAILED
        if (result.devicesKnown) {
            if (selected != result.address) {
                invalidateSave()
                if (!authorizationFailed) {
                    retainOutcome = false
                    messageId = R.string.controller_reading
                    detail = ""
                }
            }
            selected = result.address
        }
        deviceListKnown = result.devicesKnown
        devices = result.devices
        snapshot = result.snapshot
        probeAssociated = result.probeAssociated
        if (!authorizationFailed) {
            when {
                result.error.isNotEmpty() -> {
                    // Preserve the completed result when a later refresh fails.
                    if (!retainOutcome) {
                        messageId = R.string.controller_read_failed
                        detail = result.error
                    } else if (result.error !in detail) {
                        detail += "\nRead details: ${result.error}"
                    }
                }
                devices.isEmpty() -> {
                    messageId = R.string.controller_disconnected
                    detail = ""
                }
                selected == null -> {
                    messageId = R.string.controller_select_device
                    detail = ""
                }
                messageId == R.string.controller_reading || messageId == R.string.controller_read_failed ||
                    messageId == R.string.controller_disconnected -> {
                    messageId = R.string.controller_read_complete
                    detail = ""
                }
            }
        }
        emit()
    }

    fun submit(request: CodecRequest, intent: SubmissionIntent, explicitLhdcEdit: Boolean,
        probeSource: LhdcReportRevision?, pending: Consumer<IntentSender>, completed: Consumer<String>) {
        val current = state()
        if (!current.canEdit || !CodecRules.valid(request, current.snapshot?.capabilities.orEmpty())) {
            messageId = R.string.controller_submit_unavailable
            emit()
            completed.accept(app.getString(messageId))
            return
        }
        val address = checkNotNull(current.selectedAddress)
        val activeRevision = current.probeReport?.takeUnless { it.needsRetest }?.revision
        val source = probeSource?.takeIf { it == activeRevision }
        beginSave(address, SaveAction.Configure(request, intent, explicitLhdcEdit, source), pending, completed)
    }

    fun dismissProbeIntro(address: String) {
        if (closed || state().let { it.busy || !it.canDiscoverProbe(address) }) return
        probePreferences.edit { putBoolean(address, true) }
        emit()
    }

    fun probeReportCleared(address: String) {
        if (closed) return
        reads.invalidate()
        if (selected == address) {
            reportRead = ReportRead(address, WriteArbiter.SHARED.probeVersion(), null)
            emit()
        } else if (reportRead?.address == address) {
            reportRead = null
        }
        refresh()
    }

    fun beginProbe(
        address: String, pending: Consumer<IntentSender>, completed: Consumer<String>,
        start: () -> Unit,
    ) {
        if (closed) return
        fun unavailable() = completed.accept(app.getString(R.string.probe_start_unavailable))
        fun startAfterAssociation() {
            if (state().probeReadiness(address) == ProbeReadiness.READY) start() else unavailable()
        }
        when (state().probeReadiness(address)) {
            ProbeReadiness.READY -> start()
            ProbeReadiness.ASSOCIATION_REQUIRED -> {
                if (!beginSave(address, SaveAction.AuthorizeProbe(::startAfterAssociation), pending, completed)) unavailable()
            }
            else -> unavailable()
        }
    }

    fun prepareEdit(pending: Consumer<IntentSender>, completed: Consumer<String>) {
        val current = state()
        if (current.canPrepareEdit)
            beginSave(checkNotNull(current.selectedAddress), SaveAction.Prepare, pending, completed)
    }

    fun setAutoRestore(address: String, enabled: Boolean,
        pending: Consumer<IntentSender>, completed: Consumer<String>) {
        beginSave(address, SaveAction.RestorePreference(enabled), pending, completed)
    }

    private fun beginSave(address: String, action: SaveAction,
        pending: Consumer<IntentSender>, completed: Consumer<String>): Boolean {
        if (closed || saving != null || profileChanging || accessMode == AccessMode.AUTHORIZING || probeBusy) return false
        val connectionBound = action !is SaveAction.RestorePreference
        val lease = if (connectionBound) WriteArbiter.SHARED.manual() ?: return false else null
        reads.invalidate()
        val transaction = SaveTransaction(
            operations.issue(), address, action,
            bluetooth.connectionGeneration.takeIf { connectionBound },
            lease, pending, completed,
        )
        saving = transaction
        operationFailure = OperationFailure.NONE
        submissionFeedback = (action as? SaveAction.Configure)?.let {
            SubmissionFeedback(transaction.id, address, it.request, it.intent, SubmissionFeedback.Status.RUNNING)
        }
        retainOutcome = false
        detail = ""
        if (action is SaveAction.RestorePreference && !action.enabled) {
            completeAuthorized(transaction)
            return true
        }
        messageId = R.string.controller_checking_association
        emit()
        val timeout = Runnable {
            if (!closed && saving == transaction && operations.isCurrent(transaction.id)) {
                failSave(transaction, R.string.controller_save_timeout, "")
            }
        }
        transaction.timeout = timeout
        main.postDelayed(timeout, 120_000)
        AssociationFlow({ current(transaction) }, object : AssociationFlow.Host {
            override fun inspect(result: (Boolean) -> Unit) = inspectAssociation(transaction, result)
            override fun associate(success: () -> Unit) = requestAssociation(transaction, success)
            override fun authorized() = completeAuthorized(transaction)
            override fun failed() = failSave(transaction, R.string.controller_association_missing, detail)
        }).start()
        return true
    }

    private fun completeAuthorized(transaction: SaveTransaction) {
        when (val action = transaction.action) {
            SaveAction.Prepare, is SaveAction.AuthorizeProbe -> {
                val notice = transaction.takeNotice()
                operations.invalidate()
                releaseSave()
                probeAssociated = true
                messageId = R.string.controller_edit_prepared
                if (action is SaveAction.AuthorizeProbe) {
                    action.onAuthorized()
                } else {
                    emit()
                    notice?.accept(app.getString(R.string.controller_options_ready))
                }
                refresh()
            }
            is SaveAction.Configure -> runWrite(transaction, action)
            is SaveAction.RestorePreference -> updateRestorePreference(transaction, action.enabled)
        }
    }

    private fun inspectAssociation(transaction: SaveTransaction, result: (Boolean) -> Unit) {
        if (!current(transaction)) return
        worker.execute {
            var linked = false
            val failure = try {
                check(bluetooth.hasPermission()) { "Nearby devices permission required" }
                if (transaction.connectionBound) {
                    check(bluetooth.connected(transaction.address) &&
                        bluetooth.connectionGeneration == transaction.connectionGeneration) { "Device connection changed" }
                }
                linked = associations.associated(transaction.address)
                null
            } catch (error: Exception) {
                describe(error)
            } catch (error: LinkageError) {
                describe(error)
            }
            main.post {
                if (!current(transaction)) return@post
                if (failure != null) failSave(transaction, R.string.controller_preflight_failed, failure)
                else result(linked)
            }
        }
    }

    private fun requestAssociation(transaction: SaveTransaction, success: () -> Unit) {
        if (!current(transaction)) return
        if (accessMode == AccessMode.SHIZUKU) {
            messageId = R.string.controller_associating_privileged
            emit()
            shizuku.associate(Process.myUid() / 100000, transaction.address) { output ->
                if (current(transaction)) {
                    detail = output
                    success()
                }
            }
        } else {
            messageId = R.string.controller_association_consent
            transaction.waitingSystem = true
            emit()
            try {
                associations.request(transaction.address,
                    { sender ->
                        if (current(transaction) && transaction.waitingSystem) transaction.showPending(sender)
                    },
                    {
                        if (current(transaction) && transaction.waitingSystem) {
                            transaction.waitingSystem = false
                            success()
                        }
                    },
                    { error ->
                        if (current(transaction)) failSave(transaction, R.string.controller_association_failed, error)
                    },
                )
            } catch (error: RuntimeException) {
                failSave(transaction, R.string.controller_association_start_failed, describe(error))
            }
        }
    }

    private fun current(transaction: SaveTransaction): Boolean =
        !closed && saving == transaction && operations.isCurrent(transaction.id) &&
            (transaction.lease?.current() != false) &&
            (!transaction.connectionBound || (selected == transaction.address &&
                bluetooth.connectionGeneration == transaction.connectionGeneration))

    /** RESULT_OK is not an association receipt; wait for onAssociationCreated. */
    fun associationActivityResult(ok: Boolean) {
        val transaction = saving
        if (!closed && transaction != null && transaction.waitingSystem && !ok) {
            failSave(transaction, R.string.controller_association_cancelled, "")
        }
    }

    private fun failSave(transaction: SaveTransaction, text: Int, error: String) {
        val notice = transaction.takeNotice()
        invalidateSave()
        if (transaction.action is SaveAction.RestorePreference) operationFailure = OperationFailure.RESTORE
        retainOutcome = true
        messageId = text
        detail = error
        emit()
        notice?.accept(app.getString(text))
        refresh()
    }

    private fun runWrite(transaction: SaveTransaction, action: SaveAction.Configure) {
        if (!current(transaction)) return
        clearWait(transaction)
        transaction.writeStarted = action.intent.applies
        messageId = if (action.intent.applies) R.string.controller_applying else R.string.controller_saving
        emit()
        val deviceName = devices.firstOrNull { it.address == transaction.address }?.name ?: transaction.address
        worker.execute {
            val result = executeSubmission(transaction, action, deviceName)
            main.post { finishSubmission(transaction, action, result) }
        }
    }

    private data class SubmissionResult(
        val outcome: ApplyEngine.Result?,
        val readback: BluetoothRepository.Snapshot?,
        val readbackMatches: Boolean,
        val error: String?,
        val profileUpdated: Boolean,
        val profileNote: String,
        val notAchieved: Boolean,
        val markedReport: LhdcReportRevision?,
    )

    private fun executeSubmission(
        transaction: SaveTransaction, action: SaveAction.Configure, deviceName: String,
    ): SubmissionResult {
        val address = transaction.address
        val (request, intent) = action
        var error: String? = null
        val outcome = try {
            val device = bluetooth.operation(address) { current(transaction) }
            val saved = if (intent.applies && request.lhdcQuality?.codec?.negotiatesTag == true) {
                profiles.get(address)?.request
            } else null
            ManualSubmission().execute(device, request, intent, saved) { current(transaction) }
        } catch (failure: Exception) {
            error = describe(failure)
            null
        } catch (failure: LinkageError) {
            error = describe(failure)
            null
        }
        val fresh = try {
            if (current(transaction)) bluetooth.read(address) else null
        } catch (failure: Exception) {
            if (error == null) error = describe(failure)
            null
        } catch (failure: LinkageError) {
            if (error == null) error = describe(failure)
            null
        }
        val confirmed = fresh?.let { CodecRules.confirmedRequest(request, it.actual) }
        var profileNote = ""
        var profileUpdated = false
        if (intent.profile != ProfileUpdate.NONE && current(transaction) && outcome?.status == ApplyEngine.Status.VERIFIED) {
            if (confirmed != null) {
                try {
                    profileUpdated = if (intent.saves) {
                        profiles.commitVerified(address, deviceName, CodecNames.actual(app.resources, fresh),
                            confirmed) { current(transaction) }
                    } else profiles.setEnabled(address, false) { current(transaction) }
                    profileNote = when {
                        !profileUpdated -> "\nProfile update not committed"
                        intent.saves -> "\nConfiguration saved"
                        else -> "\nAutomatic restore disabled; saved parameters unchanged"
                    }
                } catch (failure: RuntimeException) {
                    profileNote = "\nProfile commit failed: ${describe(failure)}"
                }
            } else {
                profileNote = "\nFinal output unavailable or changed; previous profile retained"
            }
        }
        val observed = fresh?.actual ?: outcome?.actual
        if (!profileUpdated && observed != null && current(transaction)) {
            try {
                profiles.rememberQualityTag(address, observed) { current(transaction) }
            } catch (failure: RuntimeException) {
                profileNote += "\nCould not update the stored LHDC tag: ${describe(failure)}"
            }
        }
        val display = fresh ?: if (current(transaction)) bluetooth.lastReported(address) else null
        val notAchieved = intent.applies && confirmed == null && fresh != null && when (outcome?.status) {
            ApplyEngine.Status.DIFFERENT -> true
            ApplyEngine.Status.VERIFIED -> fresh.actual.id != null
            else -> false
        }
        val source = action.probeSource
        val markedReport = if (notAchieved && source != null && current(transaction) && bluetooth.hasPermission()) {
            try {
                source.takeIf { LhdcProbeReportStore.get(app).markNeedsRetest(it) }
            } catch (failure: RuntimeException) {
                Log.w("CodecController", "Could not mark LHDC probe report for retesting", failure)
                null
            }
        } else null
        return SubmissionResult(outcome, display, confirmed != null, error, profileUpdated, profileNote,
            notAchieved, markedReport)
    }

    private fun finishSubmission(transaction: SaveTransaction, action: SaveAction.Configure, result: SubmissionResult) {
        if (!current(transaction)) return
        val (_, intent, explicitLhdcEdit) = action
        val (outcome, fresh, readbackMatches, failure, profileUpdated, profileNote) = result
        val saved = intent.saves && profileUpdated
        val disablesRestore = intent.profile == ProfileUpdate.DISABLE_RESTORE
        val verified = outcome?.status == ApplyEngine.Status.VERIFIED && readbackMatches
        val notice = transaction.takeNotice()
        operations.invalidate()
        releaseSave()
        val keepSelection = intent.applies && !verified && explicitLhdcEdit
        if (!keepSelection) editorRevision++
        snapshot = fresh
        retainOutcome = true
        messageId = when {
            outcome == null -> R.string.controller_operation_failed
            !intent.applies && !verified -> if (fresh != null && !readbackMatches) {
                R.string.controller_save_actual_changed
            } else {
                R.string.controller_save_unverified
            }
            else -> when (outcome.status) {
                ApplyEngine.Status.VERIFIED -> when {
                    !verified -> R.string.controller_readback_changed
                    disablesRestore && !profileUpdated -> R.string.controller_restore_change_failed
                    intent.applies -> R.string.controller_apply_verified
                    saved -> R.string.controller_profile_saved
                    else -> R.string.controller_verified_not_saved
                }
                ApplyEngine.Status.DIFFERENT -> R.string.controller_different
                ApplyEngine.Status.UNVERIFIED -> R.string.controller_unverified
                ApplyEngine.Status.CANCELLED -> R.string.controller_cancelled
            }
        }
        detail = if (outcome == null) failure.orEmpty()
            else outcome.detail + failure?.let { "\nCurrent state read: $it" }.orEmpty() + profileNote
        val notAchieved = result.notAchieved
        val cached = reportRead
        val report = cached?.report
        if (report != null && report.revision == result.markedReport) {
            reportRead = cached.copy(report = report.copy(needsRetest = true))
        }
        submissionFeedback?.takeIf { it.id == transaction.id }?.let {
            submissionFeedback = it.completed(verified, profileUpdated, notAchieved)
        }
        emit()
        val completed = when {
            explicitLhdcEdit && (!verified || (intent.saves && !saved)) -> R.string.controller_save_failed
            !verified -> messageId
            disablesRestore -> if (profileUpdated) R.string.controller_restore_disabled
                else R.string.controller_restore_change_failed
            !intent.saves -> R.string.controller_applied
            !saved -> if (intent.applies) R.string.controller_applied_not_saved else R.string.controller_save_failed
            intent.applies -> R.string.controller_applied_and_saved
            else -> R.string.controller_saved
        }
        if (!notAchieved) notice?.accept(app.getString(completed))
        if (profileUpdated) DevicePresence.sync(app)
    }

    fun acknowledgeConfigurationFailure(feedback: SubmissionFeedback): Boolean {
        if (submissionFeedback != feedback || feedback.status != SubmissionFeedback.Status.NOT_ACHIEVED) return false
        submissionFeedback = feedback.copy(status = SubmissionFeedback.Status.FINISHED)
        emit()
        return true
    }

    private fun cancelProfileWork() {
        profileJobs.invalidate()
        profileChanging = false
    }

    private fun updateRestorePreference(transaction: SaveTransaction, enabled: Boolean) {
        clearWait(transaction)
        messageId = R.string.controller_checking_restore
        emit()
        worker.execute {
            val failure = try {
                check(profiles.setEnabled(transaction.address, enabled) { current(transaction) }) {
                    "No configuration for this device"
                }
                null
            } catch (error: RuntimeException) {
                describe(error)
            }
            main.post {
                if (!current(transaction)) return@post
                if (failure != null) {
                    failSave(transaction, R.string.controller_restore_change_failed, failure)
                    return@post
                }
                val notice = transaction.takeNotice()
                operations.invalidate()
                releaseSave()
                retainOutcome = true
                messageId = if (enabled) R.string.controller_restore_enabled else R.string.controller_restore_disabled
                detail = ""
                emit()
                notice?.accept(app.getString(messageId))
                DevicePresence.sync(app)
                refresh()
            }
        }
    }

    private fun changeProfiles(success: Int, retryPendingRestores: Boolean = false, change: () -> Boolean) {
        if (closed || saving != null || accessMode == AccessMode.AUTHORIZING || profileChanging || probeBusy) return
        val token = profileJobs.issue()
        profileChanging = true
        operationFailure = OperationFailure.NONE
        emit()
        worker.execute {
            var completed = false
            val failure = try {
                if (!closed && profileJobs.isCurrent(token)) completed = change()
                null
            } catch (error: RuntimeException) {
                describe(error)
            }
            main.post {
                if (closed || !profileJobs.isCurrent(token)) return@post
                profileChanging = false
                retainOutcome = true
                operationFailure = when {
                    failure != null -> OperationFailure.PROFILE
                    completed -> OperationFailure.NONE
                    else -> OperationFailure.PROFILE_CHANGED
                }
                messageId = when {
                    failure != null -> R.string.controller_profile_change_failed
                    completed -> success
                    else -> R.string.library_changed
                }
                detail = failure.orEmpty()
                emit()
                if (failure == null && completed) {
                    DevicePresence.sync(app)
                    if (retryPendingRestores) RestoreService.requestCheck(app)
                }
            }
        }
    }

    fun removeProfile(address: String, revision: Long) =
        changeProfiles(R.string.controller_profile_deleted) { profiles.remove(address, revision) }

    fun pauseRestore(paused: Boolean) {
        if (paused) WriteArbiter.SHARED.cancelAutomatic()
        changeProfiles(if (paused) R.string.controller_restore_paused else R.string.controller_restore_resumed,
            retryPendingRestores = !paused) {
            profiles.setPaused(paused)
            true
        }
    }

    override fun close() {
        closed = true
        operations.invalidate()
        reads.invalidate()
        releaseSave()
        cancelProfileWork()
        worker.shutdownNow()
        bluetoothLease.close()
        shizuku.close()
    }

    private fun describe(error: Throwable): String {
        var cause = error
        while (true) {
            val next = cause.cause ?: break
            if (next === cause) break
            cause = next
        }
        return "${cause.javaClass.simpleName}: ${cause.message}"
    }

    private companion object {
        const val ShizukuModeKey = "shizuku"
    }
}
