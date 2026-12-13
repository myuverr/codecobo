// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.annotation.SuppressLint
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
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.RestoreCodecQueue
import com.myuverr.codecobo.core.RestoreEngine
import com.myuverr.codecobo.core.WriteArbiter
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
    private var lastTrace = Trace(RestoreTrace.id(), "restore_lifecycle")
    @Volatile private var activeTrace: Trace? = null

    override fun onCreate() {
        super.onCreate()
        profiles = ProfileStore(this)
        activeService = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == VolumeAction) {
            startVolume()
            return START_NOT_STICKY
        }
        val trace = Trace(intent?.getStringExtra("trace.id") ?: RestoreTrace.id(),
            intent?.getStringExtra("trace.source") ?: "unattributed_request")
        lastTrace = trace
        trace.log(this, "restore.handler_entered", "startId=$startId flags=$flags")
        if (intent?.action == PAUSE) {
            pauseCodec(trace)
            return START_NOT_STICKY
        }
        val queuedProbeVersion = intent?.getLongExtra(ProbeVersion, -1L) ?: -1L
        if (queuedProbeVersion < 0 || !BackgroundStatus.bluetoothReady(this)) {
            trace.log(this, "restore.handler_skipped", "probeVersion=$queuedProbeVersion savingPause=$savingPause")
            settleForeground()
            return START_NOT_STICKY
        }
        try {
            trace.log(this, "restore.foreground_promotion_started")
            promote(volumeOnly = savingPause && volumeRunning, pauseAvailable = !savingPause)
            trace.log(this, "restore.foreground_promoted")
        } catch (error: RuntimeException) {
            trace.failure(this, "restore.foreground_failed", error)
            profiles.backgroundError("Foreground promotion failed: $error")
            settleForeground()
            return START_NOT_STICKY
        }
        val receiptDeadline = intent?.getLongExtra(ReceiptDeadline, Long.MAX_VALUE) ?: Long.MAX_VALUE
        if (savingPause || !canReceiveCodec(queuedProbeVersion, receiptDeadline)) {
            trace.log(this, "restore.handler_skipped", "savingPause=$savingPause receipt_checked=true")
            settleForeground()
            return START_NOT_STICKY
        }
        try {
            if (bluetoothLease == null) {
                associations = CompanionAssociations(this)
                bluetoothLease = BluetoothRuntime.acquire(this) {
                    (activeTrace ?: lastTrace).log(this, "bluetooth.changed",
                        "generation=${bluetoothLease?.repository()?.connectionGeneration}")
                }
                trace.log(this, "bluetooth.bind_requested")
                bluetooth.bind()
                trace.log(this, "bluetooth.bind_returned", "readiness_not_confirmed=true")
            }
        } catch (error: RuntimeException) {
            trace.failure(this, "bluetooth.bind_failed", error)
            profiles.backgroundError("Cannot bind Bluetooth service: $error")
            settleForeground()
            return START_NOT_STICKY
        } catch (error: LinkageError) {
            trace.failure(this, "bluetooth.bind_failed", error)
            profiles.backgroundError("Cannot bind Bluetooth service: $error")
            settleForeground()
            return START_NOT_STICKY
        }
        val address = ProfileStore.address(intent?.getStringExtra("address"))
        val session = intent?.getLongExtra("session", 0) ?: 0
        val previous = codec.batch
        val batch = codec.enqueue(CodecJob(address, session, queuedProbeVersion, trace, receiptDeadline))
        if (previous !== batch) {
            watchdog = Runnable { if (codec.batch === batch) timeout() }
                .also { main.postDelayed(it, 60_000) }
        }
        trace.log(this, "restore.queued", "pending=${codec.pending} device=$address session=$session")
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

    private val vendorRestored = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun runCodec(run: RestoreCodecQueue.Run<CodecJob>) {
        val job = run.request
        val (address, session, probeVersion, trace) = job
        val batch = run.batch
        if (!job.canStart(batch)) return
        activeTrace = trace
        trace.log(this, "restore.job_started")
        try {
            vendorModes(address, trace)
            if (!profiles.active()) {
                trace.log(this, "restore.handler_skipped", "reason=profiles_inactive")
                return
            }
            if (address != null) restore(address, session, job, batch) else scan(job, batch)
        } catch (error: Exception) {
            codecFailed(trace, error, batch, probeVersion)
        } catch (error: LinkageError) {
            codecFailed(trace, error, batch, probeVersion)
        } finally {
            trace.log(this, "restore.job_finished", "cancelled=${batch.cancelled}")
            activeTrace = null
        }
    }

    /**
     * A device-side mode is put back on connection, whether or not a codec configuration is saved.
     * Re-applying a mode that already holds makes the earbuds restart and reconnect, which lands here
     * again, so only a mode that disagrees with the reported state is restored.
     */
    private fun vendorModes(address: String?, trace: Trace) {
        if (address == null || destroyed) return
        val last = vendorRestored[address]
        val now = SystemClock.elapsedRealtime()
        if (last != null && now - last < VENDOR_DEBOUNCE_MS) {
            trace.log(this, "vendor.mode_skipped", "device=$address reason=recently_restored")
            return
        }
        try {
            val modes = VendorModeStore(this).modes(address)
            if (modes.isEmpty()) return
            vendorRestored[address] = now
            val control = VendorModeControl(this)
            val id = RestoreTrace.id()
            for ((mode, enabled) in modes) {
                if (destroyed) return
                when (val matches = modeMatches(address, mode, enabled)) {
                    null -> trace.log(this, "vendor.mode_skipped",
                        "device=$address mode=$mode reason=state_unreadable")
                    true -> trace.log(this, "vendor.mode_skipped",
                        "device=$address mode=$mode reason=state_already_matches")
                    else -> {
                        trace.log(this, "vendor.mode_started", "device=$address mode=$mode enabled=$enabled")
                        val outcome = control.apply(address, mode, enabled, null) { changed, restore ->
                            bluetooth.applyLowLatency(address, changed, restore)
                        }
                        for (line in outcome.lines)
                            RestoreTrace.event(this, id, "vendor", "vendor." + mode.name.lowercase(), line)
                        trace.log(this, "vendor.mode_finished", "device=$address mode=$mode ok=${outcome.ok}")
                    }
                }
            }
        } catch (error: RuntimeException) {
            trace.failure(this, "vendor.mode_failed", error)
        } catch (error: LinkageError) {
            trace.failure(this, "vendor.mode_failed", error)
        }
    }

    /** Whether the earbuds already report the state a switch implies, or null when unreadable. */
    private fun modeMatches(address: String, mode: VendorMode, enabled: Boolean): Boolean? {
        for (attempt in 0 until VENDOR_READ_ATTEMPTS) {
            if (destroyed) return null
            try {
                val snapshot = bluetooth.read(address)
                val observed = if (mode == VendorMode.HI_RES) {
                    snapshot.capabilities.any {
                        it.sampleRateMask and android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_96000 != 0
                    }
                } else snapshot.actual?.specific?.three?.and(1L) == 1L
                return observed == enabled
            } catch (_: SecurityException) {
                return null
            } catch (error: Exception) {
                if (attempt == VENDOR_READ_ATTEMPTS - 1) return null
                try {
                    Thread.sleep(VENDOR_READ_PAUSE_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            } catch (error: LinkageError) {
                return null
            }
        }
        return null
    }

    private fun codecFailed(trace: Trace, error: Throwable, batch: RestoreCodecQueue.Batch<CodecJob>, probeVersion: Long) {
        trace.failure(this, "restore.failed", error)
        profiles.backgroundError("Restore incomplete: $error") { batch.eligible(WriteArbiter.SHARED, probeVersion) }
    }

    private fun pauseCodec(trace: Trace) {
        val pause = beginCodecPause() ?: return
        trace.log(this, "restore.pause_requested", "codec_work_stopped=true")
        val accepted = profiles.execute {
            try {
                profiles.setPaused(true)
                DevicePresence.sync(this)
            } catch (error: RuntimeException) {
                profiles.backgroundError("Task stopped but pause state could not be saved completely; check the app: $error")
            } finally {
                main.post { pause.close() }
            }
        }
        if (!accepted) {
            trace.log(this, "restore.pause_not_persisted", "reason=storage_queue_full")
            pause.close()
        }
    }

    private fun hostVolume() {
        if (volumeHost == null)
            volumeHost = AbsoluteVolumeControl.get(this).host { main.post(::settleForeground) }
    }

    private fun startVolume() {
        try {
            promote(volumeOnly = !codecRunning)
            hostVolume()
            settleForeground()
        } catch (error: RuntimeException) {
            volumeFailed(error)
        } catch (error: LinkageError) {
            volumeFailed(error)
        }
    }

    private fun volumeFailed(error: Throwable) {
        RestoreTrace.failure(this, "", "absolute_volume", "volume.foreground_failed", error)
        settleForeground()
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
            lastTrace.failure(this, "notification.refresh_failed", error)
        }
    }

    private fun scan(job: CodecJob, batch: RestoreCodecQueue.Batch<CodecJob>) {
        val trace = job.trace
        var found = emptyList<BluetoothRepository.DeviceInfo>()
        for (i in 1..20) {
            if (!job.canStart(batch) || !profiles.active()) break
            trace.log(this, "restore.devices_read_started", "n=$i")
            try {
                found = bluetooth.devices()
                trace.log(this, "restore.devices_read_finished", "count=${found.size}")
                break
            } catch (error: SecurityException) {
                trace.failure(this, "restore.devices_read_failed", error)
                throw error
            } catch (error: Exception) {
                trace.failure(this, "restore.devices_waiting", error)
                if (i == 20) throw error
                Thread.sleep(500)
            }
        }
        for (device in found) {
            if (!job.canStart(batch) || !profiles.active()) {
                trace.log(this, "restore.scan_cancelled", "reason=closed_or_profiles_inactive")
                return
            }
            val session = profiles.pendingRestoreSession(device.address)
            if (session != 0L) restore(device.address, session, job, batch)
        }
    }

    private fun restore(
        address: String, session: Long, job: CodecJob, batch: RestoreCodecQueue.Batch<CodecJob>,
    ) {
        val (_, _, probeVersion, trace, receiptDeadline) = job
        if (batch.cancelled) return
        val profile = profiles.get(address)
        if (profile == null || !profile.enabled || profiles.paused() || batch.cancelled) {
            trace.log(this, "restore.device_skipped", "device=$address reason=profile_inactive_or_handler_closed")
            return
        }
        val revision = profile.revision
        val attempt = "device=$address session=$session revision=$revision"
        val arbiter = WriteArbiter.SHARED
        val eligible = BooleanSupplier { batch.eligible(arbiter, probeVersion) }
        trace.log(this, "restore.claim_started", "$attempt ${profiles.describeSession(address)}")
        if (!profiles.claim(address, session, revision) {
                eligible.asBoolean && SystemClock.elapsedRealtime() < receiptDeadline
            }) {
            trace.log(this, "restore.claim_skipped", "$attempt ${profiles.describeSession(address)}")
            return
        }
        trace.log(this, "restore.claimed", attempt)
        profiles.recordResult(address, session, revision,
            "Restore started for this connection; not yet verified and not evidence of applied settings", eligible = eligible)
        val lease = batch.acquire(arbiter, probeVersion)
        if (lease == null) {
            trace.log(this, "restore.write_lease_unavailable", attempt)
            profiles.recordResult(address, session, revision, "Another codec operation took priority; skipped this connection",
                eligible = eligible)
            return
        }
        try {
            restoreClaimed(profile, session, trace, attempt, batch, lease, eligible)
        } finally {
            batch.release(lease)
        }
    }

    private fun restoreClaimed(
        profile: DeviceProfile, session: Long, trace: Trace, attempt: String,
        batch: RestoreCodecQueue.Batch<CodecJob>, lease: WriteArbiter.Lease, eligible: BooleanSupplier,
    ) {
        val address = profile.address
        val revision = profile.revision
        val generation = bluetooth.connectionGeneration
        val mode = getSharedPreferences("mode", MODE_PRIVATE)
        val requestedMode = mode.getBoolean("shizuku", false)
        trace.log(this, "restore.check", "$attempt generation=$generation shizuku=$requestedMode")
        fun runtimeInvalidation() = when {
            batch.cancelled -> "batch_cancelled"
            !lease.current() -> "write_lease_invalid"
            bluetooth.connectionGeneration != generation ->
                "connection_generation_changed previous=$generation -> ${bluetooth.connectionGeneration}"
            mode.getBoolean("shizuku", false) != requestedMode -> "mode_changed"
            else -> null
        }
        val invalidLogged = AtomicBoolean()
        val current = BooleanSupplier {
            val reason = runtimeInvalidation() ?: if (!profiles.current(address, session, revision))
                "session_or_profile_invalid" else runtimeInvalidation()
            if (reason != null && invalidLogged.compareAndSet(false, true))
                trace.log(this, "restore.invalidated", "$attempt reason=$reason")
            reason == null
        }
        val operation = bluetooth.operation(address, authorized = { current.asBoolean },
            admitSetter = { batch.admitSetter(lease) },
            setterReturned = lease::finishAutomaticSetter, current = { runtimeInvalidation() == null })
        val host = object : RestoreEngine.Host {
            private var snapshots = 0
            override fun associated(): Boolean {
                trace.log(this@RestoreService, "restore.association_check_started", attempt)
                return associations.associated(address).also {
                    trace.log(this@RestoreService, "restore.association_check_finished", "associated=$it")
                }
            }
            override fun connected() = observed(trace, "connection_check", attempt, { "connected=$it" }) {
                operation.connected()
            }
            override fun snapshot() = observed(trace, "snapshot_read", "n=${++snapshots} $attempt",
                { "actual=${it.actual} capabilities=${it.capabilities.size}" }) {
                val snapshot = bluetooth.read(address)
                RestoreEngine.Ready(snapshot.actual, snapshot.capabilities)
            }
            override fun sessionLhdcTag(id: CodecId): Long? = operation.sessionLhdcTag(id)
            override fun write(request: CodecRequest): ApplyEngine.PendingWrite? =
                observed(trace, "write", "$attempt target=$request", { "verification_pending=${it != null}" }, "returned") {
                    operation.write(request)
                }
        }
        val result = RestoreEngine({ Thread.sleep(500) }, ApplyEngine()).restore(profile.request, host, current)
        trace.log(this, "restore.finished", "$attempt status=${result.status} actual=${result.actual}")
        if (current.asBoolean && profiles.recordResult(address, session, revision,
                "${result.status} · ${result.detail}\nTarget: ${profile.request}\nLast observed output: ${result.actual ?: "Unavailable"}",
                result.actual, eligible = { eligible.asBoolean && lease.current() })) {
            if (!batch.cancelled) bluetooth.refreshAfterRestore(generation)
            profiles.backgroundError("", eligible)
        }
    }

    private inline fun <T> observed(
        trace: Trace, step: String, detail: String, summary: (T) -> String,
        completed: String = "finished", action: () -> T,
    ): T {
        trace.log(this, "restore.${step}_started", detail)
        return try {
            action().also { trace.log(this, "restore.${step}_$completed", summary(it)) }
        } catch (error: Exception) {
            trace.failure(this, "restore.${step}_failed", error)
            throw error
        } catch (error: LinkageError) {
            trace.failure(this, "restore.${step}_failed", error)
            throw error
        }
    }

    private fun timeout() {
        if (!codecRunning) return
        (activeTrace ?: lastTrace).log(this, "restore.watchdog_timeout",
            "pending=${codec.pending} inflight_binder_cannot_be_interrupted=true")
        stopCodecBatch()
        profiles.backgroundError("Restore timed out; stale codec work will not continue when the system call returns")
        settleForeground()
    }

    private fun stopCodecBatch() {
        codec.cancel()
        clearWatchdog()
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
        lastTrace.log(this, "restore.handler_destroyed", "pending=${codec.pending}")
        destroyed = true
        activeService = null
        stopCodecBatch()
        volumeHost?.close()
        volumeHost = null
        submitted?.let { CodecWorker.remove(it) }
        bluetoothLease?.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private data class CodecJob(
        val address: String?, val session: Long, val probeVersion: Long, val trace: Trace, val receiptDeadline: Long,
    ) {
        fun canStart(batch: RestoreCodecQueue.Batch<CodecJob>) =
            !batch.cancelled && canReceiveCodec(probeVersion, receiptDeadline)
    }

    private data class Trace(val id: String, val source: String) {
        fun log(context: Context, stage: String, detail: String = "") = RestoreTrace.event(context, id, source, stage, detail)
        fun failure(context: Context, stage: String, error: Throwable) = RestoreTrace.failure(context, id, source, stage, error)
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

        // Both Pause entry points reserve this before revoking a batch, and close it on Main.
        internal fun beginCodecPause(): AutoCloseable? {
            if (pendingPause != null) return null
            val token = Any()
            pendingPause = token
            cancelCodecWork()
            return AutoCloseable {
                if (pendingPause === token) {
                    pendingPause = null
                    activeService?.settleForeground()
                }
            }
        }

        internal fun cancelCodecWork() {
            activeService?.let {
                it.stopCodecBatch()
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

        @JvmStatic fun requestCheck(
            context: Context, address: String?, source: String, id: String, expectedSession: Long,
            queuedProbeVersion: Long, receiptDeadline: Long = Long.MAX_VALUE, eligible: BooleanSupplier,
        ): CompletableFuture<Boolean> {
            val handoff = CompletableFuture<Boolean>()
            val trace = Trace(id, source)
            fun canDispatch(): Boolean {
                if (eligible.asBoolean && canReceiveCodec(queuedProbeVersion, receiptDeadline)) return true
                trace.log(context, "restore.skipped", "reason=receipt_expired_or_probe_changed")
                return false
            }
            trace.log(context, "restore.requested", "device=$address")
            val store = ProfileStore(context)
            val accepted = store.execute {
                var dispatched = false
                try {
                    if (!canDispatch()) return@execute
                    if (address == null && !store.hasPendingRestore()) {
                        trace.log(context, "restore.skipped", "reason=no_pending_session")
                        return@execute
                    }
                    if (!BackgroundStatus.bluetoothReady(context)) {
                        trace.log(context, "restore.skipped", "reason=bluetooth_or_permission_not_ready")
                        store.backgroundError("Not started: check Nearby devices permission and Bluetooth")
                        return@execute
                    }
                    val intent = Intent(context, RestoreService::class.java)
                        .putExtra("trace.id", id).putExtra("trace.source", source).putExtra(ProbeVersion, queuedProbeVersion)
                        .putExtra(ReceiptDeadline, receiptDeadline)
                    if (address != null) {
                        val session = store.pendingRestoreSession(address)
                        if (session == 0L || expectedSession >= 0 && session != expectedSession) {
                            trace.log(context, "restore.skipped", "reason=no_pending_session_or_session_changed")
                            return@execute
                        }
                        intent.putExtra("address", address).putExtra("session", session)
                    }
                    if (!canDispatch()) return@execute
                    trace.log(context, "restore.dispatch_started", "device=$address session=${intent.getLongExtra("session", 0)}")
                    context.startForegroundService(intent)
                    dispatched = true
                    trace.log(context, "restore.dispatch_returned", "awaiting_handler=true")
                } catch (error: RuntimeException) {
                    trace.failure(context, "restore.dispatch_failed", error)
                    store.backgroundError("Cannot start restore service: ${error.javaClass.simpleName}: ${error.message}")
                } finally {
                    handoff.complete(dispatched)
                }
            }
            if (!accepted) {
                trace.log(context, "restore.dispatch_rejected", "reason=storage_queue_full")
                handoff.complete(false)
            }
            return handoff
        }

        internal fun requestVolumeCheck(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, RestoreService::class.java).setAction(VolumeAction))
            true
        } catch (error: RuntimeException) {
            RestoreTrace.failure(context, "", "absolute_volume", "volume.dispatch_failed", error)
            false
        }
    }
}

private const val VENDOR_DEBOUNCE_MS = 60_000L
private const val VENDOR_READ_ATTEMPTS = 12
private const val VENDOR_READ_PAUSE_MS = 500L
