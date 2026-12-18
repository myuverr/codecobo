// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.myuverr.codecobo.core.WriteArbiter
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.function.BooleanSupplier

/** Resolves connected devices from system events with bounded waits. */
internal object DeviceConnectionChecks {
    private const val RECEIPT_BUDGET_MILLIS = 10_000L
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val states = IdentityHashMap<Context, State>()

    /** Receipt deadline includes time queued behind Binder calls. */
    class Completion(private val context: Context, private val callback: Runnable?, val probeVersion: Long) : Runnable {
        constructor(context: Context, callback: Runnable?) : this(context, callback, WriteArbiter.SHARED.probeVersion())

        val deadline = SystemClock.elapsedRealtime() + RECEIPT_BUDGET_MILLIS
        val id: String = RestoreTrace.id()
        private var completed = false

        init {
            if (callback != null) main.postDelayed(this, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        }

        val isExpired: Boolean get() = SystemClock.elapsedRealtime() >= deadline

        fun canRestore(): Boolean = !isExpired && WriteArbiter.SHARED.automaticEligible(probeVersion)

        override fun run() {
            if (callback == null) return
            if (Looper.myLooper() !== main.looper) {
                main.post(this)
                return
            }
            if (completed) return
            completed = true
            main.removeCallbacks(this)
            try {
                callback.run()
            } catch (error: RuntimeException) {
                RestoreTrace.failure(context, "", "connection_check", "connection.receipt_failed", error)
            }
        }
    }

    private class Request(
        val address: String?,
        val appearing: Boolean,
        val restore: Boolean,
        val source: String,
        val done: Completion,
        val epoch: Long,
        val associationId: Int,
        val session: Long,
        private val eligible: BooleanSupplier,
    ) {
        fun current(): Boolean = !done.isExpired && eligible.asBoolean

        val isCompanion: Boolean get() = associationId >= 0

        fun key(): RequestKey {
            // A later appearance cannot replace a queued, targeted disappearance check.
            return RequestKey(address, restore, associationId, isCompanion && appearing, session)
        }
    }

    private data class RequestKey(
        val address: String?, val restore: Boolean, val associationId: Int, val appearing: Boolean, val session: Long,
    )

    private class State(val context: Context) {
        private val pending = LinkedHashMap<RequestKey, Request>()
        var active: Job? = null

        fun enqueue(request: Request) {
            val key = request.key()
            val previous = pending[key]
            if (previous != null) {
                pending[key] = request
                previous.done.run()
                return
            }
            if (pending.size >= 16) {
                log(request, "connection.check_skipped", "reason=queue_full")
                request.done.run()
                return
            }
            pending[key] = request
            next()
        }

        fun next() {
            while (active == null && pending.isNotEmpty()) {
                val first = pending.entries.iterator()
                val request = first.next().value
                first.remove()
                if (!request.current()) {
                    log(request, "connection.request_expired", "reason=expired_or_no_longer_eligible")
                    request.done.run()
                    continue
                }
                val job = Job(this, request)
                active = job
                job.begin()
            }
            if (active == null && pending.isEmpty()) states.remove(context)
        }

        fun log(request: Request, stage: String, detail: String) {
            RestoreTrace.event(context, request.done.id, request.source, stage, detail)
        }
    }

    private class Job(private val state: State, private val request: Request) {
        private lateinit var lease: BluetoothRuntime.Lease
        @Volatile private var valid = true
        private val timeout = Runnable(::onTimeout)

        private fun onTimeout() {
            if (!valid) return
            valid = false
            state.log(request, "connection.check_timeout", "awaiting_inflight_call=true replacement_reader=false")
            request.done.run()
            release()
            // Keep the slot occupied until Binder returns.
        }

        fun begin() {
            state.log(request, "connection.check_started",
                "device=${request.address} appearing=${request.appearing} restore=${request.restore}")
            try {
                lease = BluetoothRuntime.acquire(state.context) {}
                lease.repository().bind()
                main.postDelayed(timeout, 15_000)
                worker.execute(::read)
            } catch (error: RuntimeException) {
                failed(error)
                finish()
            } catch (error: LinkageError) {
                failed(error)
                finish()
            }
        }

        private fun read() {
            var found: List<BluetoothRepository.DeviceInfo>? = null
            var error: Throwable? = null
            var generation = 0L
            var eligible = true
            val repository = lease.repository()
            val address = request.address
            try {
                if (request.isCompanion) {
                    eligible = address != null && address == DevicePresence.resolve(state.context, request.associationId) &&
                        DevicePresence.codecWanted(state.context, address)
                }
                for (attempt in 1..20) {
                    if (!eligible || !valid || !request.current() || !repository.enabled()) break
                    generation = repository.connectionGeneration
                    try {
                        found = repository.devices()
                        val ready = address == null || !request.appearing ||
                            found.any { it.address == address && !repository.disconnectedHint(it.address) }
                        if (ready || attempt == 20) break
                    } catch (error: IllegalStateException) {
                        if (attempt == 20) throw error
                    }
                    Thread.sleep(500)
                }
            } catch (failure: Exception) {
                error = failure
            } catch (failure: LinkageError) {
                error = failure
            }
            try {
                if (valid && request.current()) {
                    when {
                        !eligible -> state.log(request, "connection.presence_skipped",
                            "reason=association_invalid_or_no_enabled_features")
                        error != null -> failed(error)
                        found != null && generation == repository.connectionGeneration -> dispatch(found, generation)
                        else -> state.log(request, "connection.check_stale", "reason=connection_generation_changed")
                    }
                }
            } catch (failure: RuntimeException) {
                failed(failure)
            } catch (failure: LinkageError) {
                failed(failure)
            } finally {
                main.post(::finish)
            }
        }

        private fun dispatch(observed: List<BluetoothRepository.DeviceInfo>, observedGeneration: Long) {
            val context = state.context
            val address = request.address
            if (!StatusNotifications.nearby(context) ||
                request.isCompanion && !DevicePresence.codecWanted(context, address)) return
            if (!canDispatch(observedGeneration)) return
            val devices = observed.filterNot { lease.repository().disconnectedHint(it.address) }
            val store = ProfileStore(context)
            // A CDM transport fall asks whether A2DP is actually absent, not whether a hint hid it.
            val disconnectEvidence = if (request.isCompanion) observed else devices
            if (address != null && !request.appearing && disconnectEvidence.none { it.address == address }) {
                store.connection(address, false) { canDispatch(observedGeneration) }
            }
            if (!canDispatch(observedGeneration)) return
            if (StatusNotifications.enabled(context) &&
                (request.restore || request.epoch == StatusNotifications.generation(context))) {
                if (devices.isNotEmpty()) BluetoothRuntime.handoff(context)
                StatusNotifications.ensureRunning(context)
            }
            if (devices.isEmpty()) {
                state.log(request, "connection.no_devices", "restore_not_requested=true")
                return
            }
            if (request.restore && request.done.canRestore() && store.active()) {
                for (device in devices) {
                    // Presence can retry a recorded A2DP connection, but observing an online device isn't a new connection.
                    if (request.session != 0L && device.address != address) continue
                    val session = store.pendingRestoreSession(device.address)
                    if (session == 0L || request.session != 0L && request.session != session) continue
                    if (canDispatch(observedGeneration)) {
                        // Keep the receipt through dispatch, not merely through I/O queue admission.
                        RestoreService.requestCheck(context, device.address, request.source, request.done.id, session,
                            request.done.probeVersion, request.done.deadline) { canDispatch(observedGeneration) }.join()
                    }
                }
            }
            state.log(request, "connection.check_ready", "actualCount=${devices.size}")
        }

        private fun canDispatch(observedGeneration: Long): Boolean =
            valid && request.current() && observedGeneration == lease.repository().connectionGeneration

        private fun failed(error: Throwable) {
            RestoreTrace.failure(state.context, request.done.id, request.source, "connection.check_failed", error)
            try {
                if (StatusNotifications.enabled(state.context)) {
                    StatusNotifications.note(state.context, "Connection check failed: ${error.javaClass.simpleName}")
                }
            } catch (_: RuntimeException) {
                // Release the receipt even if tracing fails.
            }
        }

        private fun release() {
            if (!::lease.isInitialized) return
            try {
                lease.close()
            } catch (error: RuntimeException) {
                RestoreTrace.failure(state.context, request.done.id, request.source, "bluetooth.release_failed", error)
            }
        }

        private fun finish() {
            valid = false
            main.removeCallbacks(timeout)
            release()
            request.done.run()
            if (state.active === this) state.active = null
            state.log(request, "connection.check_finished", "")
            state.next()
        }
    }

    fun requestWithReceipt(
        context: Context, address: String?, appearing: Boolean, restore: Boolean,
        source: String, receipt: Completion, eligible: BooleanSupplier,
    ) {
        enqueue(context, address, appearing, restore, source, receipt, -1, 0, eligible)
    }

    fun associated(
        context: Context, associationId: Int, address: String?, appearing: Boolean, receipt: Completion,
        session: Long, stillPresent: BooleanSupplier,
    ) {
        val source = if (session == 0L) "companion_presence" else "companion_committed_connection"
        enqueue(context, address, appearing, true, source, receipt, associationId, session, stillPresent)
    }

    private fun enqueue(
        context: Context, address: String?, appearing: Boolean, restore: Boolean,
        source: String, receipt: Completion, associationId: Int, session: Long, stillPresent: BooleanSupplier,
    ) {
        val app = context.applicationContext
        val request = Request(ProfileStore.address(address), appearing, restore, source, receipt,
            StatusNotifications.generation(app), associationId, session, stillPresent)
        main.post { states.computeIfAbsent(app, ::State).enqueue(request) }
    }
}
