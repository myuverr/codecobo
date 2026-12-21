// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.myuverr.codecobo.core.WriteArbiter
import com.myuverr.codecobo.core.normalizeBluetoothAddress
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
                log(previous, "connection.request_replaced") { reference("replacement", request.done.id) }
                previous.done.run()
                return
            }
            if (pending.size >= 16) {
                log(request, "connection.check_skipped") { code("reason", "queue_full") }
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
                    log(request, "connection.request_expired") { flag("deadline_elapsed", request.done.isExpired) }
                    request.done.run()
                    continue
                }
                val job = Job(this, request)
                active = job
                job.begin()
            }
            if (active == null && pending.isEmpty()) states.remove(context)
        }

        fun log(request: Request, stage: String, facts: DiagnosticFields.() -> Unit = {}) =
            RestoreTrace.event(context, request.done.id, request.source, stage, request.address, facts)
    }

    private class Job(private val state: State, private val request: Request) {
        private val store = ProfileStore(state.context)
        private val notificationCheck = StatusNotifications.beginCheck(request.epoch)
        private lateinit var lease: BluetoothRuntime.Lease
        @Volatile private var valid = true
        private val timeout = Runnable(::onTimeout)

        private fun onTimeout() {
            if (!valid) return
            valid = false
            state.log(request, "connection.check_timeout")
            request.done.run()
            release()
            // Keep the slot occupied until Binder returns.
        }

        fun begin() {
            state.log(request, "connection.check_started") {
                flag("appearing", request.appearing); flag("restore_requested", request.restore)
                number("association", request.associationId.takeIf { request.isCompanion })
                number("expected_session", request.session.takeIf { it != 0L })
            }
            var bindingGeneration: Long? = null
            try {
                lease = BluetoothRuntime.acquire(state.context) {}
                val repository = lease.repository()
                bindingGeneration = repository.connectionGeneration
                repository.bind()
                main.postDelayed(timeout, 15_000)
                worker.execute(::read)
            } catch (error: RuntimeException) {
                failed(error, bindingGeneration)
                finish()
            } catch (error: LinkageError) {
                failed(error, bindingGeneration)
                finish()
            }
        }

        private fun read() {
            var found: List<BluetoothRepository.DeviceInfo>? = null
            var error: Throwable? = null
            var generation = 0L
            var observedSession: StoredSession? = null
            var eligible = true
            var polls = 0
            var bluetoothEnabled: Boolean? = null
            val started = SystemClock.elapsedRealtime()
            val repository = lease.repository()
            var failureGeneration = repository.connectionGeneration
            val address = request.address
            // A2DP status checks follow an authoritative broadcast that already recorded the edge.
            val disconnectTarget = address?.takeIf { request.isCompanion && !request.appearing }
            try {
                if (request.isCompanion) {
                    val lookup = address?.let { DevicePresence.resolve(state.context, request.associationId) }
                    val resolved = lookup?.getOrNull()
                    eligible = address != null && address == resolved && DevicePresence.codecWanted(state.context, address)
                    if (!eligible) state.log(request, "connection.presence_skipped") {
                        code("reason", when {
                            lookup == null -> "address_unavailable"
                            lookup.isFailure -> "query_failed"
                            resolved == null -> "no_normal_match"
                            address != resolved -> "association_changed"
                            else -> "codec_not_requested"
                        })
                        lookup?.exceptionOrNull()?.let(::failure)
                    }
                }
                for (attempt in 1..20) {
                    if (!eligible || !valid || !request.current()) break
                    failureGeneration = repository.connectionGeneration
                    val enabled = repository.enabled()
                    bluetoothEnabled = enabled
                    if (!enabled) break
                    // Bind an inference to the persisted session before asking Bluetooth, not after its answer.
                    val session = if (disconnectTarget != null) {
                        val connected = store.connectedSession(disconnectTarget)
                        if (!valid || !request.current()) break
                        connected
                    } else null
                    generation = repository.connectionGeneration
                    failureGeneration = generation
                    polls++
                    try {
                        found = repository.devices()
                        observedSession = session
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
            state.log(request, "connection.polls_ended") {
                number("polls", polls); number("found", found?.size); number("generation", generation.takeIf { polls > 0 })
                flag("bluetooth_enabled", bluetoothEnabled)
                number("duration_ms", SystemClock.elapsedRealtime() - started)
            }
            try {
                dispatchSafely(failureGeneration) {
                    if (requestCurrent()) {
                        when {
                            !eligible -> Unit
                            error != null -> failed(error, failureGeneration)
                            found != null && generation == repository.connectionGeneration ->
                                dispatch(found, generation, observedSession)
                            else -> state.log(request, "connection.check_no_current_read") {
                                code("reason", if (found == null) "no_read" else "generation_changed")
                            }
                        }
                    } else state.log(request, "connection.check_invalidated")
                }
            } finally {
                main.post(::finish)
            }
        }

        private fun dispatch(
            observed: List<BluetoothRepository.DeviceInfo>, observedGeneration: Long, observedSession: StoredSession?,
        ) {
            val context = state.context
            val address = request.address
            if (!StatusNotifications.nearby(context)) {
                state.log(request, "connection.dispatch_skipped") { code("reason", "nearby_permission_missing") }
                return
            }
            if (request.isCompanion && !DevicePresence.codecWanted(context, address)) {
                state.log(request, "connection.dispatch_skipped") { code("reason", "codec_not_requested") }
                return
            }
            if (!canDispatch(observedGeneration)) return
            val devices = observed.filterNot { lease.repository().disconnectedHint(it.address) }
            // A CDM transport fall asks whether A2DP is actually absent, not whether a hint hid it.
            if (observedSession != null && observed.none { it.address == observedSession.address }) {
                store.recordInferredDisconnect(observedSession) { canDispatch(observedGeneration) }
            }
            if (!canDispatch(observedGeneration)) return
            val notificationEpoch = StatusNotifications.generation(context)
            if (StatusNotifications.enabled(context) && (request.restore || request.epoch == notificationEpoch)) {
                if (devices.isNotEmpty()) BluetoothRuntime.handoff(context)
                val refresh = StatusNotifications.prepareRefresh(context, notificationEpoch)
                // Query on the worker; apply on the same main queue as consent changes and receipt cleanup.
                main.post {
                    dispatchSafely(observedGeneration) {
                        StatusNotifications.applyRefresh(context, refresh,
                            requestCurrent = ::requestCurrent,
                            connectionCurrent = { connectionCurrent(observedGeneration) },
                        )
                    }
                }
            }
            if (devices.isEmpty()) {
                state.log(request, "connection.no_devices")
                return
            }
            var candidates = 0
            val restoreAllowed = request.restore && request.done.canRestore()
            if (restoreAllowed) {
                for (device in devices) {
                    // Presence can retry a recorded A2DP connection, but observing an online device isn't a new connection.
                    if (request.session != 0L && device.address != address) continue
                    val selected = store.restoreCandidate(device.address)
                    val session = selected.pendingSession(request.session.takeUnless { it == 0L })
                    if (session == null) {
                        RestoreTrace.event(context, request.done.id, request.source, "connection.candidate_skipped", device.address) {
                            candidate(selected)
                            if (selected.pendingSession() != null) number("expected_session", request.session)
                        }
                        continue
                    }
                    candidates++
                    if (canDispatch(observedGeneration)) {
                        // Keep the receipt through dispatch, not merely through I/O queue admission.
                        RestoreService.requestCheck(context, device.address, request.source, RestoreTrace.id(), session,
                            request.done.probeVersion, request.done.deadline, parentReceipt = request.done.id) {
                            canDispatch(observedGeneration)
                        }.join()
                    }
                }
            }
            state.log(request, "connection.check_ready") {
                number("connected", devices.size); number("pending_candidates", candidates)
                flag("restore_requested", request.restore); flag("restore_allowed", restoreAllowed)
            }
        }

        private fun requestCurrent(): Boolean = valid && request.current()

        private fun connectionCurrent(observedGeneration: Long): Boolean =
            observedGeneration == lease.repository().connectionGeneration

        private fun canDispatch(observedGeneration: Long): Boolean = requestCurrent() && connectionCurrent(observedGeneration)

        private inline fun dispatchSafely(observedGeneration: Long, action: () -> Unit) {
            try {
                action()
            } catch (failure: RuntimeException) {
                failed(failure, observedGeneration)
            } catch (failure: LinkageError) {
                failed(failure, observedGeneration)
            }
        }

        private fun failed(error: Throwable, observedGeneration: Long?) {
            RestoreTrace.failure(state.context, request.done.id, request.source, "connection.check_failed", error, request.address)
            val report = Runnable {
                try {
                    StatusNotifications.noteIfCurrent(state.context, notificationCheck,
                        "Connection check failed: ${error.javaClass.simpleName}") {
                        requestCurrent() && (observedGeneration == null || connectionCurrent(observedGeneration))
                    }
                } catch (_: RuntimeException) {
                    // Reporting a failure must not interfere with the connection check's receipt.
                }
            }
            // A main-queue failure must report before its receipt is finalized, not after another queue turn.
            if (Looper.myLooper() === main.looper) report.run() else main.post(report)
        }

        private fun release() {
            if (!::lease.isInitialized) return
            try {
                lease.close()
            } catch (error: RuntimeException) {
                RestoreTrace.failure(state.context, request.done.id, request.source, "bluetooth.release_failed", error, request.address)
            }
        }

        private fun finish() {
            valid = false
            main.removeCallbacks(timeout)
            release()
            request.done.run()
            if (state.active === this) state.active = null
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
        val request = Request(normalizeBluetoothAddress(address), appearing, restore, source, receipt,
            StatusNotifications.generation(app), associationId, session, stillPresent)
        main.post { states.computeIfAbsent(app, ::State).enqueue(request) }
    }
}
