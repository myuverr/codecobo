// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.MainThread
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.RestoreCodecQueue
import com.myuverr.codecobo.core.RestoreEngine
import com.myuverr.codecobo.core.WriteArbiter
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier

/** Hosts the two independent kinds of reconnect work in one short-lived foreground service. */
class RestoreService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val codec = RestoreCodecQueue<CodecJob>()
    private var submitted: Runnable? = null
    private lateinit var profiles: ProfileStore
    private lateinit var associations: CompanionAssociations
    private var bluetoothLease: BluetoothRuntime.Lease? = null
    private val bluetooth get() = requireNotNull(bluetoothLease).repository()
    private var destroyed = false
    private var promoted = false
    private val savingPause get() = pendingPause != null
    private var lastStart = 0
    private val codecRunning get() = codec.pending > 0
    private var volumeHost: AutoCloseable? = null
    private val volumeRunning get() = volumeHost != null && AbsoluteVolumeControl.get(this).busy
    private var watchdog: Runnable? = null
    private lateinit var serviceTrace: DiagnosticOperation

    override fun onCreate() {
        super.onCreate()
        serviceTrace = DiagnosticOperation(this, "restore_lifecycle", null)
        profiles = ProfileStore(this)
        activeService = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == VolumeAction) {
            val volume = DiagnosticOperation(this, "absolute_volume", null, intent.getStringExtra("trace.id") ?: RestoreTrace.id())
            volume.event("volume.handler_entered") { number("start_id", startId) }
            startVolume(volume)
            return START_NOT_STICKY
        }
        val address = normalizeBluetoothAddress(intent?.getStringExtra("address"))
        val trace = DiagnosticOperation(this, intent?.getStringExtra("trace.source") ?: "unattributed_request", address,
            intent?.getStringExtra("trace.id") ?: RestoreTrace.id())
        trace.event("restore.handler_entered") {
            number("start_id", startId); number("flags", flags)
            number("session", intent?.getLongExtra("session", 0)?.takeIf { it > 0 })
        }
        if (intent?.action == PAUSE) {
            trace.event("restore.pause_requested") { flag("paused", true) }
            requestCodecPause(this, profiles, main, paused = true, trace)
            return START_NOT_STICKY
        }
        val queuedProbeVersion = intent?.getLongExtra(ProbeVersion, -1L) ?: -1L
        val readiness = if (queuedProbeVersion < 0) null else BackgroundStatus.bluetoothReadiness(this)
        if (readiness != BackgroundStatus.BluetoothReadiness.READY) {
            trace.event("restore.handler_skipped") {
                code("reason", if (readiness == null) "no_probe_version" else "bluetooth_not_ready")
                choice("bluetooth", readiness)
            }
            settleForeground()
            return START_NOT_STICKY
        }
        try {
            trace.event("restore.foreground_promotion_started")
            promote(volumeOnly = savingPause && volumeRunning, pauseAvailable = !savingPause)
            trace.event("restore.foreground_promoted")
        } catch (error: RuntimeException) {
            trace.failure("restore.foreground_failed", error)
            settleForeground()
            return START_NOT_STICKY
        }
        val receiptDeadline = intent?.getLongExtra(ReceiptDeadline, Long.MAX_VALUE) ?: Long.MAX_VALUE
        if (savingPause || !canReceiveCodec(queuedProbeVersion, receiptDeadline)) {
            trace.event("restore.handler_skipped") {
                code("reason", if (savingPause) "pause_pending" else "receipt_expired_or_probe_changed")
            }
            settleForeground()
            return START_NOT_STICKY
        }
        try {
            if (bluetoothLease == null) {
                associations = CompanionAssociations(this)
                bluetoothLease = BluetoothRuntime.acquire(this) {
                    serviceTrace.event("bluetooth.changed",
                    ) { number("generation", bluetoothLease?.repository()?.connectionGeneration) }
                }
                trace.event("bluetooth.bind_requested")
                bluetooth.bind()
                trace.event("bluetooth.bind_returned")
            }
        } catch (error: RuntimeException) {
            trace.failure("bluetooth.bind_failed", error)
            settleForeground()
            return START_NOT_STICKY
        } catch (error: LinkageError) {
            trace.failure("bluetooth.bind_failed", error)
            settleForeground()
            return START_NOT_STICKY
        }
        val session = intent?.getLongExtra("session", 0) ?: 0
        val previous = codec.batch
        val batch = codec.enqueue(CodecJob(address, session, queuedProbeVersion, trace, receiptDeadline))
        if (previous !== batch) {
            watchdog = Runnable { if (codec.batch === batch) timeout() }
                .also { main.postDelayed(it, 60_000) }
        }
        trace.event("restore.queued") { number("pending", codec.pending); number("session", session) }
        runNextCodec()
        hostVolume()
        return START_NOT_STICKY
    }

    private fun runNextCodec() {
        val run = codec.take() ?: return
        val command = Runnable {
            try {
                runCodec(run)
            } finally {
                main.post {
                    submitted = null
                    codec.finish(run)
                    if (!codecRunning) clearWatchdog()
                    if (!destroyed) {
                        runNextCodec()
                        settleForeground()
                    }
                }
            }
        }
        submitted = command
        CodecWorker.execute(command)
    }

    private fun runCodec(run: RestoreCodecQueue.Run<CodecJob>) {
        val job = run.request
        val (address, session, _, trace) = job
        val batch = run.batch
        if (!job.canStart(batch)) {
            trace.event("restore.job_skipped") { flag("batch_cancelled", batch.cancelled) }
            return
        }
        trace.event("restore.job_started")
        try {
            val availability = profiles.restoreAvailability()
            if (availability != RestoreAvailability.ACTIVE) {
                trace.event("restore.job_skipped") { choice("availability", availability) }
                return
            }
            if (address != null) restore(address, session, job, batch) else scan(job, batch)
        } catch (error: Exception) {
            trace.failure("restore.job_failed", error)
        } catch (error: LinkageError) {
            trace.failure("restore.job_failed", error)
        } finally {
            trace.event("restore.job_finished") { flag("cancelled", batch.cancelled) }
        }
    }

    private fun hostVolume() {
        if (volumeHost == null)
            volumeHost = AbsoluteVolumeControl.get(this).host { main.post(::settleForeground) }
    }

    private fun startVolume(trace: DiagnosticOperation) {
        try {
            promote(volumeOnly = !codecRunning)
            trace.event("volume.foreground_promoted")
            hostVolume()
            settleForeground()
        } catch (error: RuntimeException) {
            trace.failure("volume.handler_failed", error)
            settleForeground()
        } catch (error: LinkageError) {
            trace.failure("volume.handler_failed", error)
            settleForeground()
        }
    }

    private fun promote(volumeOnly: Boolean, pauseAvailable: Boolean = !volumeOnly && !savingPause) {
        startForeground(NotificationId, RestoreNotification.build(this, volumeOnly, pauseAvailable),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        promoted = true
    }

    private fun settleForeground() {
        if (destroyed || codecRunning) return
        if (savingPause || (volumeHost != null && !AbsoluteVolumeControl.get(this).releaseIdleHost())) {
            if (promoted) refreshNotification()
        } else {
            volumeHost?.close()
            volumeHost = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            promoted = false
            stopSelfResult(lastStart)
        }
    }

    private fun refreshNotification() {
        try {
            getSystemService(NotificationManager::class.java).notify(NotificationId,
                RestoreNotification.build(this, volumeOnly = !codecRunning && volumeRunning, pauseAvailable = codecRunning))
        } catch (error: RuntimeException) {
            serviceTrace.failure("notification.refresh_failed", error)
        }
    }

    private fun scan(job: CodecJob, batch: RestoreCodecQueue.Batch<CodecJob>) {
        val trace = job.trace
        var found = emptyList<BluetoothRepository.DeviceInfo>()
        var attempts = 0
        val started = SystemClock.elapsedRealtime()
        trace.event("restore.devices_wait_started")
        try {
            for (i in 1..20) {
                if (!job.canStart(batch)) break
                val availability = profiles.restoreAvailability()
                if (availability != RestoreAvailability.ACTIVE) {
                    trace.event("restore.devices_wait_stopped") { choice("availability", availability) }
                    break
                }
                attempts++
                try {
                    found = bluetooth.devices()
                    break
                } catch (error: SecurityException) {
                    throw error
                } catch (error: Exception) {
                    if (i == 1 || i == 20) trace.failure("restore.devices_not_ready", error)
                    if (i == 20) throw error
                    Thread.sleep(500)
                }
            }
        } finally {
            trace.event("restore.devices_wait_ended") {
                number("polls", attempts); number("count", found.size)
                number("duration_ms", SystemClock.elapsedRealtime() - started)
            }
        }
        for (device in found) {
            if (!job.canStart(batch)) {
                trace.event("restore.scan_cancelled")
                return
            }
            val selected = profiles.restoreCandidate(device.address)
            val session = selected.pendingSession()
            if (session != null) restore(device.address, session, job, batch)
            else trace.forDevice(device.address).event("restore.scan_candidate_skipped") { candidate(selected) }
        }
    }

    private fun restore(
        address: String, session: Long, job: CodecJob, batch: RestoreCodecQueue.Batch<CodecJob>,
    ) {
        val trace = job.trace.forDevice(address)
        val probeVersion = job.probeVersion
        if (!job.canStart(batch)) {
            trace.event("restore.device_skipped") { number("session", session); code("reason", "job_ineligible") }
            return
        }
        val profile = profiles.get(address)
        if (profile == null || !profile.enabled) {
            trace.event("restore.device_skipped") {
                number("session", session); code("reason", if (profile == null) "no_profile" else "disabled")
            }
            return
        }
        val lease = batch.acquire(WriteArbiter.SHARED, probeVersion)
        if (lease == null) {
            trace.event("restore.write_lease_unavailable") {
                number("session", session); number("revision", profile.revision)
            }
            return
        }
        try {
            restorePending(profile, session, job, batch, lease)
        } finally {
            batch.release(lease)
        }
    }

    private fun restorePending(
        profile: DeviceProfile, session: Long, job: CodecJob,
        batch: RestoreCodecQueue.Batch<CodecJob>, lease: WriteArbiter.Lease,
    ) {
        val probeVersion = job.probeVersion
        val address = profile.address
        val revision = profile.revision
        val generation = bluetooth.connectionGeneration
        val trace = DiagnosticOperation(this, job.trace.source, address)
        val worker = Thread.currentThread()
        val mode = ShizukuSelection(this)
        val modeRevision = mode.dispatchRevision
        val requestedMode = mode.requested
        fun runtimeInvalidation() = when {
            batch.cancelled -> "batch_cancelled"
            !lease.current() -> "write_lease_invalid"
            worker.isInterrupted -> "worker_interrupted"
            bluetooth.connectionGeneration != generation ->
                "connection_generation_changed"
            mode.requested != requestedMode -> "mode_changed"
            else -> null
        }
        // The receipt limits when preparation can start, not how long an admitted job can run.
        trace.event("restore.attempt_started") {
            reference("request", job.trace.id)
            number("session", session); number("revision", revision); number("generation", generation)
            flag("shizuku_requested", requestedMode); target(profile.request)
        }
        val exclusion = when {
            !profiles.pendingRestore(address, session, revision) -> "no_pending_session"
            !job.canStart(batch) -> "job_ineligible"
            else -> runtimeInvalidation()
        }
        if (exclusion != null) {
            trace.event("restore.attempt_skipped") { code("reason", exclusion) }
            return
        }
        val runtimeCurrent = BooleanSupplier { runtimeInvalidation() == null }
        fun checkPersistedEligibility(check: () -> Boolean): Boolean = try {
            check()
        } catch (error: RuntimeException) {
            if (runtimeCurrent.asBoolean) trace.failure("restore.eligibility_read_failed", error)
            false
        }
        val invalidLogged = AtomicBoolean()
        val current = BooleanSupplier {
            val reason = runtimeInvalidation() ?: if (checkPersistedEligibility { profiles.current(address, session, revision) }) {
                runtimeInvalidation()
            } else "session_or_profile_invalid"
            if (reason != null && invalidLogged.compareAndSet(false, true))
                trace.event("restore.invalidated") { code("reason", reason) }
            reason == null
        }
        val claim = BooleanSupplier {
            val claimed = checkPersistedEligibility { profiles.claim(address, session, revision, runtimeCurrent) }
            trace.event(if (claimed) "restore.claimed" else "restore.claim_skipped")
            claimed
        }
        val host = object : RestoreEngine.Host {
            override fun associated(): Boolean {
                val observed = associations.association(address)
                trace.event("restore.association_checked") { choice("result", observed) }
                return observed == CompanionAssociations.Observation.ASSOCIATED
            }
            override fun snapshot(): RestoreEngine.Ready {
                val snapshot = bluetooth.read(address)
                return RestoreEngine.Ready(snapshot.actual, snapshot.capabilities, direct = snapshot.direct)
            }
            override fun readinessStarted() = trace.event("restore.readiness_started")

            override fun readinessFinished(evidence: RestoreEngine.Readiness) = trace.event("restore.readiness_finished") {
                number("polls", evidence.polls); number("disconnected", evidence.disconnected)
                number("incomplete", evidence.incomplete); number("read_failures", evidence.failures)
                number("duration_ms", TimeUnit.NANOSECONDS.toMillis(evidence.durationNanos))
                flag("ready", evidence.ready != null); flag("direct", evidence.ready?.direct)
                number("capabilities", evidence.ready?.capabilities?.size)
                actual(evidence.ready?.actual)
                evidence.lastFailure?.let { code("last_read_exception", it.javaClass.name) }
            }

            override fun failed(error: Throwable) = trace.failure("restore.execution_failed", error)

            override fun operation(authorize: () -> Boolean, onWriteDisconnected: () -> Unit): ApplyEngine.Device =
                bluetooth.operation(address, authorized = authorize,
                    admitSetter = { batch.admitSetter(lease) }, onWriteDisconnected = {
                        onWriteDisconnected()
                        trace.event("restore.target_disconnected")
                    }, setterReturned = lease::finishAutomaticSetter, diagnostic = trace,
                    dispatchCurrent = BooleanSupplier {
                        !batch.cancelled && lease.current() && modeRevision != null && mode.dispatchRevision === modeRevision &&
                            profiles.publishedRestoreCurrent(address, revision)
                    }, current = runtimeCurrent)
        }
        val result = RestoreEngine({ Thread.sleep(500) }, ApplyEngine())
            .restore(profile.request, host, claim, runtimeCurrent, current)
        trace.event("restore.finished") { restoreResult(result) }
        if (result.status == RestoreEngine.Status.CANCELLED) return
        val finalization = try {
            profiles.finishRestore(address, session, revision, result.qualityObservation, runtimeCurrent)
        } catch (error: RuntimeException) {
            trace.failure("restore.finalization_failed", error)
            throw error
        }
        trace.event("restore.finalized") { choice("status", finalization) }
        if (finalization == RestoreFinalization.NO_LONGER_CURRENT) return
        if (runtimeCurrent.asBoolean) bluetooth.refreshAfterRestore(generation)
    }

    private fun timeout() {
        if (!codecRunning) return
        serviceTrace.event("restore.watchdog_timeout") { number("pending", codec.pending) }
        stopCodecBatch("watchdog_timeout")
        settleForeground()
    }

    private fun stopCodecBatch(reason: String) {
        val pending = codec.pending
        val waiting = codec.cancel()
        clearWatchdog()
        for (job in waiting) job.trace.event("restore.queue_cancelled") {
            code("reason", reason); number("session", job.session.takeIf { it > 0 })
        }
        if (pending != 0) serviceTrace.event("restore.batch_cancelled") {
            code("reason", reason); number("pending", pending)
        }
    }

    private fun clearWatchdog() {
        watchdog?.let { main.removeCallbacks(it) }
        watchdog = null
    }

    override fun onConfigurationChanged(configuration: Configuration) {
        super.onConfigurationChanged(configuration)
        if (codecRunning || volumeRunning) refreshNotification()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceTrace.event("restore.handler_destroyed") { number("pending", codec.pending) }
        destroyed = true
        activeService = null
        stopCodecBatch("handler_destroyed")
        volumeHost?.close()
        volumeHost = null
        submitted?.let { CodecWorker.remove(it) }
        bluetoothLease?.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private data class CodecJob(
        val address: String?, val session: Long, val probeVersion: Long, val trace: DiagnosticOperation, val receiptDeadline: Long,
    ) {
        fun canStart(batch: RestoreCodecQueue.Batch<CodecJob>) =
            !batch.cancelled && canReceiveCodec(probeVersion, receiptDeadline)
    }

    companion object {
        const val CHANNEL = "codec_restore"
        const val PAUSE = "com.myuverr.codecobo.PAUSE_RESTORE"
        private const val NotificationId = 42
        private const val ProbeVersion = "probe.version"
        private const val ReceiptDeadline = "receipt.deadline"
        private const val VolumeAction = "com.myuverr.codecobo.CHECK_ABSOLUTE_VOLUME"
        @SuppressLint("StaticFieldLeak") // Main, from onCreate to onDestroy.
        private var activeService: RestoreService? = null
        private var pendingPause: Any? = null

        /** False means a competing pause prevented entry, before any storage work or UI busy state. */
        @MainThread
        internal fun requestCodecPause(
            context: Context, profiles: ProfileStore, main: Handler, paused: Boolean, trace: DiagnosticOperation,
            beforeQueue: () -> Unit = {},
            reportFailure: ((RuntimeException) -> Unit)? = null,
            completed: (saved: Boolean) -> Unit = {},
        ): Boolean {
            val pause = if (paused) {
                if (pendingPause != null) {
                    trace.pauseRejected(true, "pause_in_progress")
                    return false
                }
                Any().also {
                    pendingPause = it
                    cancelCodecWork("pause_requested")
                }
            } else null
            beforeQueue()

            fun finish(saved: Boolean) {
                if (pause != null && pendingPause === pause) {
                    pendingPause = null
                    activeService?.settleForeground()
                }
                completed(saved)
            }

            val accepted = profiles.execute {
                var saved = false
                try {
                    profiles.setPaused(paused, trace)
                    saved = true
                    DevicePresence.sync(context)
                } catch (error: RuntimeException) {
                    // The store already records unconfirmed persistence; callers may also retain storage history.
                    if (reportFailure != null) reportFailure(error)
                    else if (saved) trace.failure("restore.pause_followup_failed", error)
                } finally {
                    main.post { finish(saved) }
                }
            }
            if (!accepted) {
                trace.pauseRejected(paused, "storage_queue_full")
                finish(false)
            }
            return true
        }

        internal fun cancelCodecWork(reason: String) {
            activeService?.let {
                it.stopCodecBatch(reason)
                it.settleForeground()
            }
        }
        // A cancelled Service may still be waiting for a Binder read. Allow one replacement
        // worker; actual codec setters still serialize across repositories.
        private val CodecWorker = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, LinkedBlockingQueue())
            .apply { allowCoreThreadTimeOut(true) }

        private fun canReceiveCodec(probeVersion: Long, deadline: Long): Boolean =
            SystemClock.elapsedRealtime() < deadline && WriteArbiter.SHARED.automaticEligible(probeVersion)

        fun requestCheck(context: Context, address: String? = null, source: String = "app_action") {
            requestCheck(context, address, source, RestoreTrace.id(), -1, WriteArbiter.SHARED.probeVersion()) { true }
        }

        fun requestCheck(
            context: Context, address: String?, source: String, id: String, expectedSession: Long,
            queuedProbeVersion: Long, receiptDeadline: Long = Long.MAX_VALUE, parentReceipt: String? = null,
            eligible: BooleanSupplier,
        ): CompletableFuture<Boolean> {
            val handoff = CompletableFuture<Boolean>()
            val trace = DiagnosticOperation(context, source, address, id)
            fun canDispatch(): Boolean {
                val callerCurrent = eligible.asBoolean
                if (callerCurrent && canReceiveCodec(queuedProbeVersion, receiptDeadline)) return true
                trace.event("restore.dispatch_skipped") {
                    code("reason", if (callerCurrent) "receipt_expired_or_probe_changed" else "caller_ineligible")
                }
                return false
            }
            trace.event("restore.requested") {
                if (parentReceipt != null) reference("receipt", parentReceipt)
                number("expected_session", expectedSession.takeIf { it >= 0 })
            }
            val store = ProfileStore(context)
            val accepted = store.execute {
                var dispatched = false
                var sessionAtDispatch: Long? = null
                try {
                    if (!canDispatch()) return@execute
                    if (address == null) {
                        val pending = store.anyPendingRestore()
                        if (pending != RestoreEligibility.PENDING) {
                            trace.event("restore.dispatch_skipped") { choice("eligibility", pending) }
                            return@execute
                        }
                    }
                    val readiness = BackgroundStatus.bluetoothReadiness(context)
                    if (readiness != BackgroundStatus.BluetoothReadiness.READY) {
                        trace.event("restore.dispatch_skipped") { choice("bluetooth", readiness) }
                        return@execute
                    }
                    val intent = Intent(context, RestoreService::class.java)
                        .putExtra("trace.id", id).putExtra("trace.source", source).putExtra(ProbeVersion, queuedProbeVersion)
                        .putExtra(ReceiptDeadline, receiptDeadline)
                    if (address != null) {
                        val selected = store.restoreCandidate(address)
                        val session = selected.pendingSession(expectedSession.takeIf { it >= 0 })
                        if (session == null) {
                            trace.event("restore.dispatch_skipped") {
                                candidate(selected)
                                if (selected.pendingSession() != null) code("reason", "session_changed")
                            }
                            return@execute
                        }
                        intent.putExtra("address", address).putExtra("session", session)
                    }
                    if (!canDispatch()) return@execute
                    sessionAtDispatch = intent.getLongExtra("session", 0).takeIf { it > 0 }
                    trace.event("restore.dispatch_started") { number("session", sessionAtDispatch) }
                    context.startForegroundService(intent)
                    dispatched = true
                    trace.event("restore.dispatch_returned") { number("session", sessionAtDispatch) }
                } catch (error: RuntimeException) {
                    trace.failure(if (error is ForegroundServiceStartNotAllowedException)
                        "restore.background_start_denied" else "restore.dispatch_failed", error) { number("session", sessionAtDispatch) }
                } finally {
                    handoff.complete(dispatched)
                }
            }
            if (!accepted) {
                trace.event("restore.dispatch_rejected") { code("reason", "storage_queue_full") }
                handoff.complete(false)
            }
            return handoff
        }

        internal fun requestVolumeCheck(context: Context): Boolean {
            val trace = DiagnosticOperation(context, "absolute_volume", null)
            trace.event("volume.dispatch_started")
            return try {
                context.startForegroundService(Intent(context, RestoreService::class.java).setAction(VolumeAction)
                    .putExtra("trace.id", trace.id))
                trace.event("volume.dispatch_returned")
                true
            } catch (error: RuntimeException) {
                trace.failure(if (error is ForegroundServiceStartNotAllowedException)
                    "volume.background_start_denied" else "volume.dispatch_failed", error)
                false
            }
        }
    }
}
