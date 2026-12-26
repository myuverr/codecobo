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
import com.myuverr.codecobo.controller.ScreenState.Authorization
import com.myuverr.codecobo.controller.ScreenState.OperationFailure
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecRequest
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
import com.myuverr.codecobo.platform.DiagnosticFields
import com.myuverr.codecobo.platform.DiagnosticOperation
import com.myuverr.codecobo.platform.LhdcProbeReportStore
import com.myuverr.codecobo.platform.ProfileStore
import com.myuverr.codecobo.platform.RestoreService
import com.myuverr.codecobo.platform.RestoreTrace
import com.myuverr.codecobo.platform.ShizukuBridge
import com.myuverr.codecobo.platform.ShizukuBridge.AssociationAttempt
import com.myuverr.codecobo.platform.ShizukuBridge.PermissionResult
import com.myuverr.codecobo.platform.pauseRejected
import com.myuverr.codecobo.platform.ShizukuSelection
import java.util.concurrent.Executors
import java.util.function.Consumer

// A fallback can refresh the display, but may repeat the very evidence that verified the write.
internal fun BluetoothRepository.Snapshot.confirmFinalTarget(target: CodecRequest): CodecRequest? =
    if (direct) CodecRules.confirmedRequest(target, actual) else null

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
    private val app = context.applicationContext
    private val shizukuSelection = ShizukuSelection(app)
    private val profiles = ProfileStore(context)
    private val associations = CompanionAssociations(context)
    private val bluetoothLease = BluetoothRuntime.acquire(context, ::onBluetoothChanged)
    private val bluetooth = bluetoothLease.repository()
    private val shizuku = ShizukuBridge(context, ::refreshAccess)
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
    private var authorization = Authorization.IDLE
    private val selectingShizuku get() = authorization == Authorization.REQUESTING && !shizukuSelection.requested
    private var operationFailure = OperationFailure.NONE
    private var retainOutcome = false
    private var profileChanging = false
    private var submissionFeedback: SubmissionFeedback? = null
    private var editorRevision = 0L
    private var messageId = R.string.controller_reading
    private var detail = ""

    var deviceListKnown = false
        private set

    private fun onBluetoothChanged() {
        if (closed) return
        val transaction = saving
        if (transaction != null && transaction.connectionBound &&
            bluetooth.connectionGeneration != transaction.connectionGeneration) {
            failSave(transaction, SaveStop.CONNECTION_CHANGED, "")
        }
        if (saving == null) refresh()
    }

    fun refreshAccess() {
        if (closed) return
        val current = state()
        if (current.shizukuReady && authorization.failureMessage != 0) {
            authorization = Authorization.IDLE
            listener(current.copy(authorization = authorization))
        } else listener(current)
    }

    fun state() = ScreenState(
        devices = devices,
        selectedAddress = selected,
        snapshot = snapshot,
        busy = saving != null || selectingShizuku || profileChanging || probeBusy,
        bluetoothPermission = bluetooth.hasPermission(),
        shizukuRequested = shizukuSelection.requested,
        shizukuReady = shizuku.ready(),
        messageId = messageId,
        operationFailure = operationFailure,
        detail = detail,
        editorRevision = editorRevision,
        savePending = saving?.let { it.connectionBound && !it.authorizingProbe } == true,
        submissionFeedback = submissionFeedback,
        probeInProgress = probeBusy,
        probeAssociated = probeAssociated,
        probeReport = reportRead?.takeIf { it.address == selected }?.report,
        probeIntroDismissed = selected?.let { probePreferences.getBoolean(it, false) } == true,
        probeAuthorizing = saving?.authorizingProbe == true,
        authorization = authorization,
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

    private fun invalidateSave(reason: String? = null) {
        if (reason != null) saving?.diagnostic?.event("submission.invalidated") { code("reason", reason) }
        submissionFeedback = null
        operations.invalidate()
        if (saving?.writeStarted == true) {
            // A failed transaction needs fresh output, but only a context change invalidates edits.
            if (reason != null) editorRevision++
            snapshot = null
        }
        releaseSave()
    }

    fun select(address: String) {
        if (probeBusy || selected == address) return
        invalidateSave("selected_device_changed")
        reads.invalidate()
        selected = address
        snapshot = null
        probeAssociated = false
        retainOutcome = false
        refresh()
    }

    fun setShizukuMode(enabled: Boolean) {
        if (closed || probeBusy) return
        val requested = shizukuSelection.requested
        if (!enabled) {
            if (!requested && authorization == Authorization.IDLE) return
            authorization = Authorization.IDLE
            shizuku.cancelPermissionRequest()
            if (requested) {
                commitAccessMode(false)
                shizuku.releaseService()
            }
            emit()
            refresh()
            return
        }
        if (authorization == Authorization.REQUESTING || requested && shizuku.ready()) return
        authorization = Authorization.REQUESTING
        val diagnostic = DiagnosticOperation(app, "shizuku", null)
        diagnostic.event("shizuku.permission_requested") { flag("already_selected", requested) }
        emit()
        shizuku.requestPermission { result ->
            diagnostic.event("shizuku.permission_returned") { choice("result", result) }
            if (closed || authorization != Authorization.REQUESTING) return@requestPermission
            authorization = when (result) {
                PermissionResult.GRANTED -> {
                    // Permission retries for an existing selection do not change the mode or interrupt codec work.
                    if (!requested) commitAccessMode(true)
                    Authorization.IDLE
                }
                PermissionResult.NOT_GRANTED -> Authorization.NOT_GRANTED
                PermissionResult.UNAVAILABLE -> Authorization.UNAVAILABLE
                PermissionResult.NO_RESULT -> Authorization.NO_RESULT
            }
            emit()
            if (!requested) refresh()
        }
    }

    private fun commitAccessMode(shizuku: Boolean) {
        invalidateSave("access_mode_changed")
        reads.invalidate()
        WriteArbiter.SHARED.cancelAutomatic()
        shizukuSelection.requested = shizuku
        operationFailure = OperationFailure.NONE
        detail = ""
        retainOutcome = false
        messageId = if (shizuku) R.string.controller_authorized else R.string.controller_system_mode_selected
    }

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
        if (saving != null || selectingShizuku || profileChanging) return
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
        if (result.devicesKnown) {
            if (selected != result.address) {
                invalidateSave("connection_selection_changed")
                retainOutcome = false
                messageId = R.string.controller_reading
                detail = ""
            }
            selected = result.address
        }
        deviceListKnown = result.devicesKnown
        devices = result.devices
        snapshot = result.snapshot
        probeAssociated = result.probeAssociated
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
        emit()
    }

    fun submit(request: CodecRequest, intent: SubmissionIntent, explicitLhdcEdit: Boolean,
        probeSource: LhdcReportRevision?, pending: Consumer<IntentSender>, completed: Consumer<String>,
        accepted: (Long) -> Unit,
    ) {
        val current = state()
        if (!current.canEdit || !CodecRules.valid(request, current.snapshot?.capabilities.orEmpty())) {
            RestoreTrace.event(app, null, "manual", "submission.not_admitted", current.selectedAddress) {
                code("reason", if (!current.canEdit) "editing_unavailable" else "invalid_target")
                target(request)
            }
            messageId = R.string.controller_submit_unavailable
            emit()
            completed.accept(app.getString(messageId))
            return
        }
        val address = checkNotNull(current.selectedAddress)
        val activeRevision = current.probeReport?.takeUnless { it.needsRetest }?.revision
        val source = probeSource?.takeIf { it == activeRevision }
        beginSave(address, SaveAction.Configure(request, intent, explicitLhdcEdit, source), pending, completed, accepted)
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
        pending: Consumer<IntentSender>, completed: Consumer<String>, accepted: ((Long) -> Unit)? = null,
    ): Boolean {
        val diagnostic = DiagnosticOperation(app, "manual", address)
        if (closed || saving != null || profileChanging || selectingShizuku || probeBusy) {
            diagnostic.event("submission.not_admitted") { code("reason", if (closed) "controller_closed" else "busy") }
            return false
        }
        val connectionBound = action !is SaveAction.RestorePreference
        val lease = if (connectionBound) WriteArbiter.SHARED.manual() ?: run {
            diagnostic.event("submission.not_admitted") { code("reason", "write_lease_unavailable") }
            return false
        } else null
        reads.invalidate()
        val transaction = SaveTransaction(
            operations.issue(), address, action,
            bluetooth.connectionGeneration.takeIf { connectionBound },
            lease, diagnostic, pending, completed,
        )
        saving = transaction
        diagnostic.event("submission.accepted") {
            number("controller_transaction", transaction.id); number("generation", transaction.connectionGeneration)
            when (action) {
                is SaveAction.Configure -> {
                    code("type", "configure"); target(action.request)
                    flag("apply", action.intent.applies); choice("profile_update", action.intent.profile)
                    number("probe_revision_ms", action.probeSource?.completedAtMillis)
                }
                is SaveAction.RestorePreference -> { code("type", "restore_preference"); flag("enabled", action.enabled) }
                is SaveAction.AuthorizeProbe -> code("type", "authorize_probe")
                SaveAction.Prepare -> code("type", "prepare_edit")
            }
        }
        operationFailure = OperationFailure.NONE
        submissionFeedback = (action as? SaveAction.Configure)?.let {
            SubmissionFeedback(transaction.id, address, it.request, it.intent, SubmissionFeedback.Status.RUNNING)
        }
        retainOutcome = false
        detail = ""
        // Bind the editor at acceptance, before any synchronous state or completion callback.
        accepted?.invoke(transaction.id)
        if (action is SaveAction.RestorePreference && !action.enabled) {
            completeAuthorized(transaction)
            return true
        }
        messageId = R.string.controller_checking_association
        emit()
        val timeout = Runnable {
            if (!closed && saving == transaction && operations.isCurrent(transaction.id)) {
                failSave(transaction, SaveStop.TIMED_OUT, "")
            }
        }
        transaction.timeout = timeout
        main.postDelayed(timeout, 120_000)
        AssociationFlow({ current(transaction) }, object : AssociationFlow.Host {
            override fun inspect(result: (Boolean) -> Unit) = inspectAssociation(transaction, result)
            override fun associate(verify: () -> Unit) = requestAssociation(transaction, verify)
            override fun authorized() = completeAuthorized(transaction)
            override fun failed() = failSave(transaction, SaveStop.ASSOCIATION_MISSING, detail)
        }).start()
        return true
    }

    private fun completeAuthorized(transaction: SaveTransaction) {
        when (val action = transaction.action) {
            SaveAction.Prepare, is SaveAction.AuthorizeProbe -> {
                transaction.diagnostic.event("submission.association_authorized")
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
        val diagnostic = transaction.diagnostic
        diagnostic.event("association.check_started")
        worker.execute {
            var linked = false
            val failure = try {
                val nearby = bluetooth.hasPermission()
                diagnostic.event("association.permission_checked") { flag("nearby", nearby) }
                check(nearby) { "Nearby devices permission required" }
                if (transaction.connectionBound) {
                    val connected = bluetooth.connected(transaction.address)
                    val sameGeneration = connected && bluetooth.connectionGeneration == transaction.connectionGeneration
                    diagnostic.event("association.connection_checked") {
                        flag("connected", connected); flag("same_generation", sameGeneration.takeIf { connected })
                    }
                    check(connected && sameGeneration) { "Device connection changed" }
                }
                val observed = associations.association(transaction.address)
                linked = observed == CompanionAssociations.Observation.ASSOCIATED
                diagnostic.event("association.check_returned") { choice("result", observed) }
                null
            } catch (error: Exception) {
                diagnostic.failure("association.check_failed", error)
                describe(error)
            } catch (error: LinkageError) {
                diagnostic.failure("association.check_failed", error)
                describe(error)
            }
            main.post {
                if (!current(transaction)) return@post
                if (failure != null) failSave(transaction, SaveStop.PREFLIGHT_FAILED, failure)
                else result(linked)
            }
        }
    }

    private fun requestAssociation(transaction: SaveTransaction, verify: () -> Unit) {
        if (!current(transaction)) return
        val diagnostic = transaction.diagnostic
        if (shizukuSelection.requested) {
            diagnostic.event("association.shizuku_requested")
            messageId = R.string.controller_associating_privileged
            emit()
            shizuku.associate(Process.myUid() / 100000, transaction.address, diagnostic) { attempt ->
                if (!current(transaction)) return@associate
                diagnostic.event("association.shizuku_returned") {
                    flag("needs_verification", attempt is AssociationAttempt.NeedsVerification)
                }
                when (attempt) {
                    AssociationAttempt.Unavailable -> failSave(transaction, SaveStop.SHIZUKU_UNAVAILABLE, "")
                    is AssociationAttempt.NeedsVerification -> {
                        detail = attempt.diagnostic
                        verify()
                    }
                }
            }
        } else {
            messageId = R.string.controller_association_consent
            transaction.waitingSystem = true
            diagnostic.event("association.system_requested")
            emit()
            try {
                associations.request(transaction.address,
                    { sender ->
                        if (current(transaction) && transaction.waitingSystem) {
                            diagnostic.event("association.system_consent_ready")
                            transaction.showPending(sender)
                        }
                    },
                    {
                        if (current(transaction) && transaction.waitingSystem) {
                            transaction.waitingSystem = false
                            diagnostic.event("association.system_created_callback")
                            verify()
                        }
                    },
                    { error ->
                        if (current(transaction)) failSave(transaction, SaveStop.ASSOCIATION_FAILED, error)
                    },
                )
            } catch (error: RuntimeException) {
                failSave(transaction, SaveStop.ASSOCIATION_START_FAILED, describe(error))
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
            failSave(transaction, SaveStop.ASSOCIATION_CANCELLED, "")
        }
    }

    private enum class SaveStop(val message: Int) {
        CONNECTION_CHANGED(R.string.controller_connection_changed),
        TIMED_OUT(R.string.controller_save_timeout),
        ASSOCIATION_MISSING(R.string.controller_association_missing),
        PREFLIGHT_FAILED(R.string.controller_preflight_failed),
        SHIZUKU_UNAVAILABLE(R.string.notice_shizuku_unavailable),
        ASSOCIATION_FAILED(R.string.controller_association_failed),
        ASSOCIATION_START_FAILED(R.string.controller_association_start_failed),
        ASSOCIATION_CANCELLED(R.string.controller_association_cancelled),
        RESTORE_PREFERENCE_FAILED(R.string.controller_restore_change_failed),
    }

    private fun failSave(transaction: SaveTransaction, stop: SaveStop, error: String) {
        val notice = transaction.takeNotice()
        val text = stop.message
        transaction.diagnostic.event("submission.stopped") { choice("reason", stop) }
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

    internal enum class ProfileCommit {
        NOT_REQUESTED, NOT_CURRENT, EXECUTION_NOT_VERIFIED, NO_CONFIRMED_FINAL_OUTPUT, NOT_COMMITTED, UNCONFIRMED, COMMITTED,
    }

    internal data class SubmissionResult(
        val outcome: ApplyEngine.Result?,
        val readback: BluetoothRepository.Snapshot?,
        val readbackMatches: Boolean,
        val error: String?,
        val profileCommit: ProfileCommit,
        val profileNote: String,
        val notAchieved: Boolean,
        val markedReport: LhdcReportRevision?,
    ) {
        val profileUpdated get() = profileCommit == ProfileCommit.COMMITTED
        val verified get() = outcome?.status == ApplyEngine.Status.VERIFIED && readbackMatches

        fun finishedFacts(intent: SubmissionIntent, fields: DiagnosticFields) = with(fields) {
            choice("status", outcome?.status)
            flag("final_output_confirmed", readbackMatches)
            flag("target_verified", verified)
            flag("apply_requested", intent.applies)
            choice("requested_profile_update", intent.profile)
            choice("profile_commit", profileCommit)
        }
    }

    private fun executeSubmission(
        transaction: SaveTransaction, action: SaveAction.Configure, deviceName: String,
    ): SubmissionResult {
        val address = transaction.address
        val (request, intent) = action
        val diagnostic = transaction.diagnostic
        var error: String? = null
        val execution = try {
            val device = bluetooth.operation(address, diagnostic = diagnostic) { current(transaction) }
            val saved = if (intent.applies && request.lhdcQuality?.codec?.negotiatesTag == true) {
                profiles.get(address)?.request
            } else null
            ManualSubmission().execute(device, request, intent, saved) { current(transaction) }
        } catch (failure: Exception) {
            diagnostic.failure("submission.execution_failed", failure)
            error = describe(failure)
            null
        } catch (failure: LinkageError) {
            diagnostic.failure("submission.execution_failed", failure)
            error = describe(failure)
            null
        }
        if (execution != null) diagnostic.event("submission.execution_returned") { manualExecution(execution) }
        val outcome = execution?.outcome
        val fresh = try {
            if (current(transaction)) bluetooth.read(address) else null
        } catch (failure: Exception) {
            diagnostic.failure("submission.final_read_failed", failure)
            if (error == null) error = describe(failure)
            null
        } catch (failure: LinkageError) {
            diagnostic.failure("submission.final_read_failed", failure)
            if (error == null) error = describe(failure)
            null
        }
        val confirmed = fresh?.confirmFinalTarget(request)
        diagnostic.event("submission.final_readback") {
            flag("matches", confirmed != null); flag("last_known", fresh?.lastKnown); actual(fresh?.actual)
        }
        var profileNote = ""
        val profileCommit = when {
            intent.profile == ProfileUpdate.NONE -> ProfileCommit.NOT_REQUESTED
            !current(transaction) -> ProfileCommit.NOT_CURRENT
            outcome?.status != ApplyEngine.Status.VERIFIED -> ProfileCommit.EXECUTION_NOT_VERIFIED
            confirmed == null -> {
                diagnostic.event("submission.profile_commit_skipped") { choice("reason", ProfileCommit.NO_CONFIRMED_FINAL_OUTPUT) }
                profileNote = "\nFinal output unavailable or changed; previous profile retained"
                ProfileCommit.NO_CONFIRMED_FINAL_OUTPUT
            }
            else -> try {
                diagnostic.event("submission.profile_commit_started") { choice("update", intent.profile) }
                var revision: Long? = null
                val committed = if (intent.saves) {
                    revision = profiles.commitVerified(address, deviceName, CodecNames.actual(app.resources, fresh),
                        confirmed) { current(transaction) }
                    revision != null
                } else profiles.setEnabled(address, false) { current(transaction) }
                diagnostic.event("submission.profile_commit_returned") {
                    flag("committed", committed); number("revision", revision)
                }
                profileNote = when {
                    !committed -> "\nProfile update not committed"
                    intent.saves -> "\nConfiguration saved"
                    else -> "\nAutomatic restore disabled; saved parameters unchanged"
                }
                if (committed) ProfileCommit.COMMITTED else ProfileCommit.NOT_COMMITTED
            } catch (failure: RuntimeException) {
                diagnostic.failure("submission.profile_commit_failed", failure)
                profileNote = "\nProfile commit failed: ${describe(failure)}"
                ProfileCommit.UNCONFIRMED
            }
        }
        val observed = fresh?.takeIf { it.direct }?.actual
        if (profileCommit != ProfileCommit.COMMITTED && observed != null && current(transaction)) {
            try {
                profiles.rememberQualityTag(address, observed) { current(transaction) }
            } catch (failure: RuntimeException) {
                profileNote += "\nCould not update the stored LHDC tag: ${describe(failure)}"
            }
        }
        val display = fresh ?: if (current(transaction)) bluetooth.lastReported(address) else null
        val notAchieved = intent.applies && fresh != null && !CodecRules.matches(request, fresh.actual) && when (outcome?.status) {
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
        return SubmissionResult(outcome, display, confirmed != null, error, profileCommit, profileNote,
            notAchieved, markedReport).also { result ->
            diagnostic.event("submission.finished") { result.finishedFacts(intent, this) }
        }
    }

    private fun finishSubmission(transaction: SaveTransaction, action: SaveAction.Configure, result: SubmissionResult) {
        if (!current(transaction)) {
            transaction.diagnostic.event("submission.ui_result_discarded")
            return
        }
        val (_, intent, explicitLhdcEdit) = action
        val (outcome, fresh, readbackMatches, failure) = result
        val profileUpdated = result.profileUpdated
        val saved = intent.saves && profileUpdated
        val disablesRestore = intent.profile == ProfileUpdate.DISABLE_RESTORE
        val verified = result.verified
        val notice = transaction.takeNotice()
        operations.invalidate()
        releaseSave()
        snapshot = fresh
        retainOutcome = true
        messageId = when {
            outcome == null -> R.string.controller_operation_failed
            !intent.applies && !verified -> if (fresh?.direct == true && !readbackMatches) {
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
            else outcome.detail + failure?.let { "\nCurrent state read: $it" }.orEmpty() + result.profileNote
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

    private fun updateRestorePreference(transaction: SaveTransaction, enabled: Boolean) {
        clearWait(transaction)
        messageId = R.string.controller_checking_restore
        emit()
        worker.execute {
            val failure = try {
                check(profiles.setEnabled(transaction.address, enabled) { current(transaction) }) {
                    "No configuration for this device"
                }
                transaction.diagnostic.event("submission.restore_preference_committed") { flag("enabled", enabled) }
                null
            } catch (error: RuntimeException) {
                transaction.diagnostic.failure("submission.restore_preference_failed", error)
                describe(error)
            }
            main.post {
                if (!current(transaction)) return@post
                if (failure != null) {
                    failSave(transaction, SaveStop.RESTORE_PREFERENCE_FAILED, failure)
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

    private val profileChangeBlocked get() = closed || saving != null || selectingShizuku || profileChanging || probeBusy

    private fun beginProfileChange() {
        profileChanging = true
        emit()
    }

    private fun finishProfileChange(result: OperationFailure, complete: (OperationFailure) -> Unit) {
        if (closed) return
        profileChanging = false
        complete(result)
        emit()
        refresh() // An access change may have deferred its Bluetooth read while storage was busy.
    }

    private fun reportProfileStorageFailure(error: RuntimeException) =
        RestoreTrace.failure(app, "", "profile_storage", "storage.operation_failed", error)

    fun removeProfile(address: String, revision: Long, complete: (OperationFailure) -> Unit) {
        if (profileChangeBlocked) return
        beginProfileChange()
        // Once accepted, local persistence belongs to the store, not the Bluetooth worker or its access mode.
        val queued = profiles.execute {
            var result = OperationFailure.PROFILE
            try {
                result = if (profiles.remove(address, revision)) OperationFailure.NONE else OperationFailure.PROFILE_CHANGED
                if (result == OperationFailure.NONE) DevicePresence.sync(app)
            } catch (error: RuntimeException) {
                reportProfileStorageFailure(error)
            } finally {
                main.post { finishProfileChange(result, complete) }
            }
        }
        if (!queued) finishProfileChange(OperationFailure.PROFILE, complete)
    }

    fun pauseRestore(paused: Boolean, complete: (OperationFailure) -> Unit) {
        val diagnostic = DiagnosticOperation(app, "pause_page", null)
        diagnostic.event("restore.pause_requested") { flag("paused", paused) }
        if (profileChangeBlocked) {
            diagnostic.pauseRejected(paused, if (closed) "controller_closed" else "busy")
            return
        }
        val started = RestoreService.requestCodecPause(app, profiles, main, paused, diagnostic,
            beforeQueue = ::beginProfileChange, reportFailure = ::reportProfileStorageFailure,
        ) { saved ->
            if (saved && !paused) RestoreService.requestCheck(app)
            finishProfileChange(if (saved) OperationFailure.NONE else OperationFailure.PROFILE, complete)
        }
        if (!started) complete(OperationFailure.PROFILE)
    }

    override fun close() {
        closed = true
        operations.invalidate()
        reads.invalidate()
        releaseSave()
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
}
