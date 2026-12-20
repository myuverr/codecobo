// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The owner dispatcher orders events. Only the attached RestoreService can run a window. */
internal class AbsoluteVolumeWork(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val startHost: () -> Boolean,
    private val runCheck: suspend (Window) -> Unit,
    private val discarded: (Window, String) -> Unit,
) {
    data class Preferences(
        val records: Map<String, String?>? = null,
        val readFailed: Boolean = false,
        val edits: Map<String, Boolean> = emptyMap(),
    ) {
        val saved = records?.keys
        val effective = saved?.minus(edits.filterValues { !it }.keys)
    }

    class Window(val id: Long, val reason: String, val started: Long, edit: Edit? = null) {
        @Volatile var edit = edit
            private set
        val editAddress get() = edit?.address

        fun adoptSystemTrigger() { edit = null }
        val deadline = started + WindowBudget
        var outputs: Set<String>? = null
        var successorReason: String? = null
    }

    class Edit internal constructor(val id: Long, val address: String, enabled: Boolean) {
        val reason = if (enabled) "preference_changed" else "preference_write_failed"
        var reservedUntil = 0L
            internal set
    }

    sealed interface EditRoute {
        data class Sample(val outputs: Set<String>?) : EditRoute
        data object Invalidated : EditRoute
    }

    enum class EditCheck { NOT_ELIGIBLE, ROUTE_INVALIDATED, OUTPUT_UNCONFIRMED, NO_ROUTED_OUTPUT, EDITED_DEVICE_NOT_ROUTED, ROUTE_QUALIFIED }

    // The worker takes this lock only for the commit decision, never for a system call.
    private val admission = Any()
    private val state = MutableStateFlow(Preferences())
    val preferences = state.asStateFlow()
    // The same identity owns the pre-save reservation and the post-save check.
    private val edits = mutableMapOf<String, Edit>()
    private var nextWorkId = 0L
    private var window: Window? = null
    private var runner: Job? = null
    private var expiry: Job? = null
    private var host: (() -> Unit)? = null
    private var requestedUntil = 0L

    val busy: Boolean get() = synchronized(admission) { hasWork() }
    val hosted: Boolean get() = synchronized(admission) { host != null }

    private fun reservationDeadline(time: Long) = edits.values.asSequence()
        .map { it.reservedUntil }.filter { it > time }.minOrNull()

    private fun hasWork() = window != null || pendingPolicy || reservationDeadline(now()) != null

    /** Natural idle shutdown and admission of a Binder receipt share one decision. */
    fun releaseIdleHost(): Boolean = synchronized(admission) {
        if (hasWork()) return@synchronized false
        host = null
        true
    }
    val checkedOutputs: Set<String>? get() = window?.outputs
    private var observedRoutes: Set<String?>? = null
    private val confirmedPreferenceRoute = MutableStateFlow<PreferenceRoute?>(null)
    val preferenceRoute = confirmedPreferenceRoute.asStateFlow()
    private var revision = 0L
    private var sampledRevision = -1L
    private var pendingPolicy = false
    val routeRevision: Long get() = synchronized(admission) { revision }

    fun invalidateRoute() {
        synchronized(admission) {
            revision++
            confirmedPreferenceRoute.value = null
        }
    }

    fun clearRouteObservation() {
        synchronized(admission) { observedRoutes = null }
    }

    fun forgetPreferenceRoute() {
        synchronized(admission) { confirmedPreferenceRoute.value = null }
    }

    // Identity expires on invalidation, even if the same devices are confirmed again.
    class PreferenceRoute(val outputs: Set<String>) {
        fun releasedBy(address: String, before: Set<String>, after: Set<String>): Boolean =
            address in outputs && address in before && outputs.none { it in after }
    }

    /** The snapshot after registration and callbacks use the same receipt path. */
    fun policyRoute(routed: Set<String?>, atRevision: Long? = null, watching: () -> Boolean): Boolean =
        synchronized(admission) {
            if (!watching() || (atRevision != null && atRevision != revision) || observedRoutes == routed)
                return@synchronized false
            observedRoutes = routed
            confirmedPreferenceRoute.value = null
            revision++
            val post = !pendingPolicy
            pendingPolicy = true
            post
        }

    fun consumePolicyRoute(eligible: Boolean) {
        val needsSample = synchronized(admission) {
            if (!pendingPolicy) return
            pendingPolicy = false
            eligible && sampledRevision != revision
        }
        if (needsSample) reconcile("media_policy_changed", newEpisode = checkedOutputs != null, routeChanged = true)
        else update()
    }

    fun recordRoute(
        routed: Set<String?>?, atRevision: Long, confirmedOutputs: Set<String>? = null,
    ): Boolean = synchronized(admission) {
        if (atRevision != revision) return@synchronized false
        if (routed != null) observedRoutes = routed
        val edited = window?.editAddress
        if (confirmedOutputs != null && (edited == null || confirmedOutputs.isEmpty() || edited in confirmedOutputs)) {
            sampledRevision = atRevision
            window?.successorReason = null
        }
        if (confirmedPreferenceRoute.value?.outputs != confirmedOutputs)
            confirmedPreferenceRoute.value = confirmedOutputs?.let(::PreferenceRoute)
        true
    }

    fun retryHosting() {
        if (!hosted && busy && now() >= requestedUntil) update()
    }

    fun loadResult(records: Map<String, String?>?) {
        publish(state.value.copy(records = records, readFailed = records == null))
    }

    fun beginEdit(address: String, enabled: Boolean): Edit? {
        val before = state.value
        val saved = before.saved ?: return null
        if (address in before.edits || (address in saved) == enabled) return null
        val edit = Edit(++nextWorkId, address, enabled)
        val prepared = (edits.put(address, edit)?.reservedUntil ?: 0L) != 0L
        publish(before.copy(edits = before.edits + (address to enabled)))
        // Losing the last routed demand ends this episode now; unrelated edits don't retire it.
        val revoked = window?.outputs?.let { address in it && !needed(it) } == true
        if (revoked) discard("preference_revoked")
        if (prepared || revoked) update()
        return edit
    }

    fun prepareEdit(address: String, outputs: Set<String>?) {
        if (outputs?.contains(address) != true) return
        val edit = edits[address] ?: return
        edit.reservedUntil = now() + PreparationBudget
        update()
    }

    fun finishEdit(address: String, records: Map<String, String?>?): Edit? {
        val before = state.value
        val enabled = before.edits[address] ?: return null
        val addsDemand = if (enabled) records != null else records == null
        publish(before.copy(records = records ?: before.records, edits = before.edits - address))
        if (addsDemand) return edits[address]
        endEdit(address)
        return null
    }

    suspend fun checkEdit(
        check: Edit,
        readOutputs: suspend () -> EditRoute,
        foreground: () -> Boolean = { false },
        onAdmitted: () -> Unit = {},
        onOutputUnavailable: () -> Unit = {},
    ): EditCheck {
        val address = check.address
        fun eligible() = edits[address] === check && state.value.effective?.contains(address) == true &&
            (hosted || requestedUntil > now() || foreground())

        try {
            if (!eligible()) return EditCheck.NOT_ELIGIBLE
            // A preparation reserves hosting, not a route. Decide with evidence valid after persistence.
            val reading = readOutputs()
            if (!eligible() || reading !is EditRoute.Sample) return EditCheck.ROUTE_INVALIDATED
            if (reading.outputs.isNullOrEmpty()) {
                onOutputUnavailable()
                return if (reading.outputs == null) EditCheck.OUTPUT_UNCONFIRMED else EditCheck.NO_ROUTED_OUTPUT
            }
            if (address !in reading.outputs) return EditCheck.EDITED_DEVICE_NOT_ROUTED
            onAdmitted()
            reconcile(check.reason, edit = check)
            return EditCheck.ROUTE_QUALIFIED
        } finally {
            if (edits[address] === check) endEdit(address)
        }
    }

    private fun endEdit(address: String) {
        if ((edits.remove(address)?.reservedUntil ?: 0L) != 0L) update()
    }

    /** A refresh adopts an existing window; a new routing episode has its own lifetime. */
    fun reconcile(
        reason: String, newEpisode: Boolean = false, routeChanged: Boolean = false, edit: Edit? = null,
    ) {
        if (state.value.effective?.isEmpty() == true) {
            cancel("no_preference")
            return
        }
        val previous = window
        // Only reuse an episode while it still represents work. Otherwise query the current route again.
        if (newEpisode || previous == null || previous.deadline <= now() ||
            previous.outputs?.let { !needed(it) } == true) {
            discard("superseded")
            synchronized(admission) { window = Window(++nextWorkId, reason, now(), edit) }
        } else if (edit == null) {
            // A real system trigger may adopt an edit's window before its route has been sampled.
            previous.adoptSystemTrigger()
            if (routeChanged) previous.successorReason = reason
        }
        update()
    }

    fun attachHost(idle: () -> Unit): AutoCloseable {
        synchronized(admission) { host = idle }
        requestedUntil = 0
        update()
        return AutoCloseable {
            if (host === idle) {
                synchronized(admission) {
                    host = null
                    pendingPolicy = false
                }
                edits.values.forEach { it.reservedUntil = 0 }
                cancel("host_stopped")
            }
        }
    }

    fun current(candidate: Window): Boolean =
        host != null && window === candidate && now() < candidate.deadline

    fun needed(outputs: Set<String>): Boolean =
        state.value.effective?.let { disabled -> outputs.any { it in disabled } } == true

    suspend fun submit(
        candidate: Window, outputs: Set<String>, sampleDeadline: Long, atRevision: Long, worker: CoroutineDispatcher,
        ready: () -> Boolean, route: () -> Set<String>?, proofCurrent: () -> Boolean, disable: () -> Unit,
    ): AbsoluteVolumeCheck.Submission = withContext(worker) {
        if (!ready()) return@withContext AbsoluteVolumeCheck.Submission.Unavailable
        val routed = route()
        val sameRoute = routed == outputs
        // From this decision to Binder submission there is no dispatch or system probe.
        val admitted = synchronized(admission) {
            val liveProof = current(candidate) && atRevision == revision && proofCurrent()
            if (liveProof && !sameRoute) confirmedPreferenceRoute.value = null
            liveProof && now() < sampleDeadline && needed(outputs)
        }
        when {
            !admitted -> AbsoluteVolumeCheck.Submission.Skipped
            !sameRoute -> AbsoluteVolumeCheck.Submission.RouteChanged(routed)
            else -> {
                disable()
                AbsoluteVolumeCheck.Submission.Written
            }
        }
    }

    private fun publish(preferences: Preferences) {
        synchronized(admission) { state.value = preferences }
    }

    fun cancel(reason: String) {
        synchronized(admission) { pendingPolicy = false }
        discard(reason)
        update()
    }

    private fun finish(candidate: Window) = synchronized(admission) {
        if (window !== candidate) return@synchronized
        // A merged event that outlived the sampling budget gets one fresh window, not a renewed budget.
        window = candidate.successorReason?.let { Window(++nextWorkId, it, now()) }
    }

    private fun discard(reason: String) {
        val old = window ?: return
        synchronized(admission) { window = null }
        runner?.cancel()
        discarded(old, reason)
    }

    private fun update() {
        expiry?.cancel()
        expiry = null
        val time = now()
        val expiredRunner = window?.takeIf { it.deadline <= time }?.let {
            finish(it)
            discarded(it, "deadline")
            runner
        }
        val next = listOfNotNull(window?.deadline, reservationDeadline(time)).minOrNull()
        if (next == null) {
            if (!busy) host?.invoke()
            expiredRunner?.cancel()
            return
        }
        expiry = scope.launch {
            delay((next - now()).coerceAtLeast(1))
            update()
        }
        // Cancellation may resume the old runner inline; finish scheduling before handing over.
        if (expiredRunner != null) {
            expiredRunner.cancel()
            return
        }
        if (host == null) {
            // A delivery already requested can take the latest intent, not its old deadline.
            if (time >= requestedUntil && startHost()) requestedUntil = next
            return
        }
        val nextWindow = window ?: return
        if (runner != null) return
        val run = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runCheck(nextWindow)
            } finally {
                finish(nextWindow)
                runner = null
                update()
            }
        }
        runner = run
        run.start()
    }

    private companion object {
        const val PreparationBudget = 2_500L
        const val WindowBudget = 4_250L
    }
}
