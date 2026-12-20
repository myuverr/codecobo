// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.myuverr.codecobo.core.AbsoluteVolumeCheck
import com.myuverr.codecobo.core.AbsoluteVolumeWork
import com.myuverr.codecobo.core.AbsoluteVolumeWork.EditRoute
import com.myuverr.codecobo.core.AbsoluteVolumeWork.Window
import com.myuverr.codecobo.core.VolumeBehavior
import com.myuverr.codecobo.core.confirmedA2dpOutputs
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/** Main orders events and admission; the sole worker performs the potentially blocking audio calls. */
@SuppressLint("StaticFieldLeak") // Stores only applicationContext.
internal class AbsoluteVolumeControl private constructor(private val app: Context) :
    SharedPreferences.OnSharedPreferenceChangeListener {
    enum class Access { SYSTEM, UNAVAILABLE, READY }
    sealed interface Notice {
        data object STORAGE_FAILED : Notice
        data object NOT_APPLIED : Notice
        data class TurnedOff(val route: AbsoluteVolumeWork.PreferenceRoute) : Notice
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val storage = Mutex()
    private val store = AbsoluteVolumePreferences(app)
    private val mode = ShizukuSelection(app)
    private val wanted get() = mode.requested && StatusNotifications.nearby(app)
    private val canCheckRoute get() = wanted && adapterOn != false
    private val _access = MutableStateFlow(if (mode.requested) Access.UNAVAILABLE else Access.SYSTEM)
    val access = _access.asStateFlow()
    private val work = AbsoluteVolumeWork(scope, SystemClock::elapsedRealtime,
        { RestoreService.requestVolumeCheck(app) }, ::execute,
        { task, reason -> report(task, reason); if (reason == "deadline") enableFeedback.clear() })
    val preferences = work.preferences
    val preferenceRoute = work.preferenceRoute

    @Volatile private var foreground: Any? = null
    @Volatile private var companion: Any? = null
    private val passive get() = foreground != null || companion != null
    private val hasRouteHolder get() = passive || work.hosted
    private var lease: BluetoothRuntime.Lease? = null
    private var routeWatch: Job? = null
    private var legacyRouteWatch = false
    private var legacyMask: Int? = null
    private var accessProbe: Job? = null
    private var readyBinder: IBinder? = null
    private var observedProxyGeneration = 0L
    private var adapterOn: Boolean? = null
    private data class Activation(val address: String?, val observedAt: Long, val removalConfirmed: Boolean = false)
    private var activation: Activation? = null
    private val connections = mutableMapOf<String, Boolean>()
    private val enableFeedback = mutableMapOf<String, (Notice) -> Unit>()

    private val legacyMediaRoutes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!legacyRouteWatch || intent.action != StreamDevicesChanged ||
                intent.getIntExtra(StreamType, -1) != AudioManager.STREAM_MUSIC) return
            val previous = intent.getIntExtra(PreviousStreamDevices, 0) and A2dpOutputTypes
            val current = intent.getIntExtra(StreamDevices, 0) and A2dpOutputTypes
            if (current == previous || current == legacyMask) return
            legacyMask = current
            topologyChanged("legacy_media_route_changed")
        }
    }

    override fun onSharedPreferenceChanged(preferences: SharedPreferences, key: String?) {
        if (key == ShizukuSelection.Key || key == null) {
            if (mode.requested) setAccess(Access.UNAVAILABLE)
            refreshAccess()
            DevicePresence.sync(app)
        }
    }

    private val received = Shizuku.OnBinderReceivedListener { main.post { refreshAccess() } }
    private val dead = Shizuku.OnBinderDeadListener {
        main.post {
            if (Shizuku.getBinder() == null) setAccess(if (mode.requested) Access.UNAVAILABLE else Access.SYSTEM)
            else refreshAccess()
        }
    }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> main.post { refreshAccess() } }

    private fun start() {
        // SharedPreferences holds a weak reference. The process-wide owner is itself the listener.
        mode.registerListener(this)
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(permission)
        refreshAccess()
        scope.launch { refreshPreferences() }
    }

    /** A visible Activity provides observation and a legal start opportunity, not a work lifetime. */
    fun observeInForeground(): AutoCloseable {
        val observation = Any()
        foreground = observation
        observe()
        return AutoCloseable {
            if (foreground === observation) {
                foreground = null
                work.forgetPreferenceRoute()
                observe()
            }
        }
    }

    /** The system-bound companion service can hand real events to a short-lived FGS. */
    fun observeInCompanion(): AutoCloseable {
        val observation = Any()
        companion = observation
        observe()
        return AutoCloseable {
            if (companion === observation) {
                companion = null
                observe()
            }
        }
    }

    fun check(reason: String) {
        refreshAccess()
        if (foreground != null) reconcile(reason)
    }

    suspend fun refreshPreferences() {
        storage.withLock {
            if (preferences.value.saved != null) return
            try {
                work.loadResult(store.read())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                work.loadResult(null)
                failure("preference.read_failed", error)
                return
            }
        }
        DevicePresence.sync(app)
        observe()
    }

    fun setEnabled(
        value: String, enabled: Boolean, name: String?, connectedAtEdit: Boolean,
        onEditStarted: () -> (Notice) -> Unit,
    ) {
        val address = ProfileStore.address(value) ?: return
        val repository = if (enabled) null else lease?.repository()
        val generation = observedProxyGeneration
        fun routeIsObserved() = repository != null && lease?.repository() === repository &&
            repository.proxyGeneration == generation &&
            (if (Build.VERSION.SDK_INT == 33) legacyRouteWatch else routeWatch?.isActive == true)

        // Sample before beginEdit can retire the current window; never infer a route from selection.
        val route = preferenceRoute.value.takeIf { routeIsObserved() }
        // Publish the in-flight edit before access or storage can suspend. The records stay committed-only.
        val edit = work.beginEdit(address, enabled) ?: return
        RestoreTrace.event(app, null, "absolute_volume", "volume.preference_edit", address) {
            number("edit", edit.id); flag("disable", enabled)
        }
        enableFeedback.remove(address)
        val feedback = onEditStarted()
        scope.launch {
            val binder = if (enabled) {
                probeAccess() ?: run {
                    work.finishEdit(address, null)
                    RestoreTrace.event(app, null, "absolute_volume", "volume.preference_not_saved", address) {
                        number("edit", edit.id); code("reason", "access_unavailable")
                    }
                    return@launch
                }
            } else null
            val preparationOutputs = when {
                !canCheckRoute -> null
                enabled -> (sampleEditOutputs() as? EditRoute.Sample)?.outputs
                else -> route?.outputs?.takeIf { route === preferenceRoute.value && routeIsObserved() }
            }
            work.prepareEdit(address, preparationOutputs.takeIf { canCheckRoute })

            val (committed, check) = storage.withLock {
                // A queued write may have outlived the access we checked before sampling.
                if (enabled && (!mode.requested || binder == null || binder !== Shizuku.getBinder() ||
                        _access.value != Access.READY)) {
                    work.finishEdit(address, null)
                    RestoreTrace.event(app, null, "absolute_volume", "volume.preference_not_saved", address) {
                        number("edit", edit.id); code("reason", "access_changed_before_commit")
                    }
                    return@launch
                }
                val before = preferences.value.saved
                val result = try {
                    store.set(address, enabled, name)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    RestoreTrace.failure(app, null, "absolute_volume", "volume.preference_write_failed", error, address) {
                        number("edit", edit.id)
                    }
                    null
                }
                val check = work.finishEdit(address, result)
                if (route != null && route === preferenceRoute.value && routeIsObserved() &&
                    before != null && result != null && route.releasedBy(address, before, result.keys)) {
                    feedback(Notice.TurnedOff(route))
                }
                if (result == null) feedback(Notice.STORAGE_FAILED)
                (result != null) to check
            }
            if (committed) {
                RestoreTrace.event(app, null, "absolute_volume", "volume.preference_saved", address) {
                    number("edit", edit.id); flag("disable", enabled)
                }
                DevicePresence.sync(app)
                observe()
            }
            if (check != null) {
                val admission = work.checkEdit(check,
                    readOutputs = {
                        val reading = if (canCheckRoute) sampleEditOutputs() else EditRoute.Invalidated
                        if (canCheckRoute) reading else EditRoute.Invalidated
                    },
                    foreground = { passive },
                    onAdmitted = { if (enabled) enableFeedback[address] = feedback },
                    onOutputUnavailable = { if (enabled && connectedAtEdit) feedback(Notice.NOT_APPLIED) })
                RestoreTrace.event(app, null, "absolute_volume", "volume.edit_route_checked", address) {
                    number("edit", edit.id); choice("admission", admission)
                }
            }
            if (!work.busy) enableFeedback.clear()
        }
    }

    // A first preference needn't have a route observer yet. Use the shared proxy and a read-only
    // route sample for edit admission; leave the system event observer's route history untouched.
    private suspend fun sampleEditOutputs(): EditRoute {
        val deadline = SystemClock.elapsedRealtime() + LookupBudget
        repeat(2) { attempt ->
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return EditRoute.Invalidated
            val revision = work.routeRevision
            val binder = Shizuku.getBinder() ?: return EditRoute.Invalidated
            val sample = readEditEvidence(binder, remaining)
            if (binder !== Shizuku.getBinder()) return EditRoute.Invalidated
            // Registration's first snapshot (or a real edge) can supersede this read.
            // Retry once inside the original budget; a stale read is not an application failure.
            if (revision != work.routeRevision) return@repeat
            if (attempt != 0 && sample == null) return EditRoute.Invalidated
            val outputs = sample?.let { (repository, evidence) ->
                evidence.confirmed(activation).takeIf { repository.volumeConnectionsCurrent(evidence.connected) }
            }
            return EditRoute.Sample(outputs)
        }
        return EditRoute.Invalidated
    }

    private suspend fun readEditEvidence(binder: IBinder, remaining: Long): Pair<BluetoothRepository, RouteEvidence>? {
        val query = scope.async(worker) {
            if (binder !== Shizuku.getBinder() || !AbsoluteVolumeAudio.ready()) return@async null
            BluetoothRuntime.acquire(app) {}.use { lease ->
                val repository = lease.repository()
                readRoute(repository, AbsoluteVolumeAudio(app))?.let { repository to it }
            }
        }
        return try {
            // End admission on time even if a synchronous Binder call is still unwinding on the worker.
            withTimeoutOrNull(remaining) { query.await() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure("volume.edit_route_failed", error)
            null
        } catch (error: LinkageError) {
            failure("volume.edit_route_failed", error)
            null
        } finally {
            query.cancel()
        }
    }

    fun bluetoothEvent(intent: Intent, manifest: Boolean = false) {
        val checkedOutputs = work.checkedOutputs
        var newEpisode = checkedOutputs != null
        val reason = when (intent.action) {
            BluetoothRepository.ActiveDeviceChanged -> {
                val address = intent.deviceAddress()
                val previous = activation
                if (previous != null && previous.address == address) null else {
                    activation = Activation(address, SystemClock.elapsedRealtime())
                    newEpisode = newEpisode || previous != null
                    if (previous == null && checkedOutputs?.contains(address) == true) null
                    else "active_device_changed"
                }
            }
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                val address = intent.deviceAddress()
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                val connected = when (state) {
                    BluetoothProfile.STATE_CONNECTED -> true
                    BluetoothProfile.STATE_DISCONNECTING, BluetoothProfile.STATE_DISCONNECTED -> false
                    else -> null
                }
                if (address == null || connected == null) null else {
                    val previous = connections.put(address, connected)
                    // An unrouted device doesn't reinitialize this episode's A2DP behavior.
                    // The live check will still see any actual change in the default media set.
                    if (previous == connected || checkedOutputs?.contains(address) == false) null else {
                        newEpisode = newEpisode || previous != null
                        "a2dp_connection_changed"
                    }
                }
            }
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                val on = when (state) {
                    BluetoothAdapter.STATE_ON -> true
                    BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> false
                    else -> null
                }
                if (on == null || on == adapterOn) null else {
                    adapterOn = on
                    connections.clear()
                    activation = null
                    work.clearRouteObservation()
                    work.forgetPreferenceRoute()
                    if (on) "bluetooth_on" else {
                        work.cancel("bluetooth_off")
                        null
                    }
                }
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> "system_start"
            else -> null
        }
        if (reason != null) topologyChanged(reason, newEpisode)
        // A warm receiver can see the event before the manifest receiver gets its FGS allowance.
        else if (manifest && adapterOn != false) work.retryHosting()
    }

    fun presenceEvent(address: String?) {
        // When provided, the association address only filters irrelevant wake-ups.
        val mac = ProfileStore.address(address)
        if (mac == null || preferences.value.saved?.contains(mac) != false) reconcile("companion_presence")
    }

    fun host(idle: () -> Unit): AutoCloseable {
        val hosting = work.attachHost(idle)
        observe()
        return AutoCloseable {
            hosting.close()
            enableFeedback.clear()
            observe()
        }
    }

    val busy get() = work.busy
    fun releaseIdleHost() = work.releaseIdleHost()

    private fun reconcile(reason: String) {
        if (canCheckRoute) work.reconcile(reason)
    }

    private fun routeChanged(reason: String, newEpisode: Boolean = work.checkedOutputs != null) {
        work.invalidateRoute()
        if (canCheckRoute) work.reconcile(reason, newEpisode, routeChanged = true)
    }

    private fun topologyChanged(reason: String, newEpisode: Boolean = work.checkedOutputs != null) {
        routeChanged(reason, newEpisode)
        observe()
    }

    private fun observe() {
        val configured = canCheckRoute && preferences.value.saved?.isNotEmpty() == true
        // A warm API 33 process can receive this even before it has a foreground host.
        if (Build.VERSION.SDK_INT == 33) observeLegacyRoutes(configured)
        val observing = configured && hasRouteHolder
        observeConnections(observing)
        observePolicyRoutes(observing)
    }

    private fun observeConnections(observing: Boolean) {
        if (!observing) {
            lease?.close()
            lease = null
            work.clearRouteObservation()
            return
        }
        if (lease != null) return
        try {
            val observation = BluetoothRuntime.acquire(app) {
                val generation = lease?.repository()?.proxyGeneration ?: return@acquire
                if (observedProxyGeneration == generation) return@acquire
                observedProxyGeneration = generation
                routeChanged("a2dp_proxy_changed")
            }
            lease = observation
            val repository = observation.repository()
            work.forgetPreferenceRoute()
            observedProxyGeneration = repository.proxyGeneration
            repository.bind()
        } catch (error: RuntimeException) {
            failure("volume.observation_failed", error)
        } catch (error: LinkageError) {
            failure("volume.observation_failed", error)
        }
    }

    private fun observePolicyRoutes(observing: Boolean) {
        if (!observing || _access.value != Access.READY || Build.VERSION.SDK_INT < 34) {
            val watch = routeWatch ?: return
            // Losing observation with saved preferences makes a later edit unprovable.
            // Ordinary teardown after the last removal needn't hide its already earned hint.
            if (preferences.value.saved?.isNotEmpty() == true) work.forgetPreferenceRoute()
            watch.cancel()
            return
        }
        if (routeWatch != null) return
        val binder = readyBinder ?: return
        val watch = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val observer = coroutineContext[Job]
            val callbackFailure = CompletableDeferred<Nothing>()
            fun receive(routed: Set<String?>, atRevision: Long? = null) {
                val post = work.policyRoute(routed, atRevision) {
                    observer?.isActive == true && binder === Shizuku.getBinder() && hasRouteHolder
                }
                if (post) main.post {
                    work.consumePolicyRoute(canCheckRoute && _access.value == Access.READY &&
                        readyBinder === Shizuku.getBinder() && hasRouteHolder)
                }
            }
            try {
                val audio = AbsoluteVolumeAudio(app)
                audio.watchMediaRoute(changed = { receive(it) },
                    failed = { callbackFailure.completeExceptionally(it) }).use {
                    // AudioService registers without an initial callback.
                    val revision = work.routeRevision
                    try {
                        receive(audio.routedA2dp(), revision)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        failure("volume.route_snapshot_failed", error)
                    } catch (error: LinkageError) {
                        failure("volume.route_snapshot_failed", error)
                    }
                    callbackFailure.await()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failure("volume.route_observer_failed", error)
            } catch (error: LinkageError) {
                failure("volume.route_observer_failed", error)
            }
        }
        routeWatch = watch
        watch.invokeOnCompletion {
            main.post {
                if (routeWatch !== watch) return@post
                routeWatch = null
                if (watch.isCancelled) observe() // A new observation lifecycle may have started during teardown.
                else work.forgetPreferenceRoute()
            }
        }
        watch.start()
    }

    private fun observeLegacyRoutes(observing: Boolean) {
        if (legacyRouteWatch == observing) return
        if (!observing) {
            legacyRouteWatch = false
            legacyMask = null
        }
        try {
            // AOSP 13 sends a protected media-stream broadcast; its mask is only a wake-up.
            if (observing) {
                app.registerReceiver(legacyMediaRoutes, IntentFilter(StreamDevicesChanged), Context.RECEIVER_EXPORTED)
                legacyRouteWatch = true
            } else app.unregisterReceiver(legacyMediaRoutes)
        } catch (error: RuntimeException) {
            failure("volume.legacy_observer_failed", error)
        }
    }

    private fun refreshAccess() {
        if (!mode.requested) {
            accessProbe?.cancel()
            setAccess(Access.SYSTEM)
        } else if (accessProbe?.isActive != true) {
            accessProbe = scope.launch { probeAccess() }
        }
    }

    private suspend fun probeAccess(): IBinder? {
        while (mode.requested) {
            val binder = Shizuku.getBinder()
            val ready = binder != null && withContext(Dispatchers.IO) { AbsoluteVolumeAudio.ready() }
            if (!mode.requested) break
            if (binder === Shizuku.getBinder()) {
                val verified = binder.takeIf { ready }
                setAccess(if (verified != null) Access.READY else Access.UNAVAILABLE, verified)
                return verified
            }
        }
        setAccess(Access.SYSTEM)
        return null
    }

    private fun setAccess(next: Access, binder: IBinder? = null) {
        val before = _access.value
        if (before == next && readyBinder === binder) return
        readyBinder = binder
        _access.value = next
        RestoreTrace.event(app, null, "absolute_volume", "volume.access_changed") {
            choice("previous", before); choice("current", next)
        }
        if (before == Access.READY || next == Access.SYSTEM) {
            routeWatch?.cancel()
            work.invalidateRoute()
            work.cancel("access_changed")
            enableFeedback.clear()
        }
        if (next == Access.READY && hasRouteHolder) topologyChanged("access_restored")
        else observe()
    }

    private suspend fun execute(task: Window) {
        task.log("volume.window_started") { code("trigger", task.reason) }
        var result: AbsoluteVolumeCheck.Result? = null
        val reason = try {
            refreshPreferences()
            when {
                preferences.value.readFailed -> "preference_read_failed"
                !wanted -> "access_unavailable"
                preferences.value.effective?.isEmpty() == true -> "no_preference"
                else -> {
                    observe()
                    val repository = lease?.repository()
                    if (repository == null) "a2dp_unavailable"
                    else checkWindow(task, repository).also { result = it }.reason
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure("volume.system_call_failed", error, task)
            "system_call_failed"
        } catch (error: LinkageError) {
            failure("volume.system_call_failed", error, task)
            "system_call_failed"
        }
        if (!work.current(task)) return
        if (result?.changedOutputs != null) {
            topologyChanged("media_route_changed")
        } else {
            report(task, reason, result)
            feedback(task, result)
        }
    }

    private suspend fun checkWindow(task: Window, repository: BluetoothRepository): AbsoluteVolumeCheck.Result {
        var access: Pair<IBinder, AbsoluteVolumeAudio>? = null
        var blocked = "shizuku_unavailable"
        var lookups = 0
        for (point in LookupPoints) {
            (task.started + point - SystemClock.elapsedRealtime()).takeIf { it > 0 }?.let { delay(it) }
            if (!work.current(task) || SystemClock.elapsedRealtime() - task.started > LookupBudget) break
            lookups++
            val revision = work.routeRevision
            val binder = Shizuku.getBinder() ?: continue
            val service = access?.takeIf { it.first === binder }?.second ?: withContext(worker) {
                if (AbsoluteVolumeAudio.ready()) AbsoluteVolumeAudio(app) else null
            }?.also { access = binder to it } ?: continue
            val initial = route(task, repository, service, revision, task.started + LookupBudget)
            if (initial == null || binder !== Shizuku.getBinder()) {
                blocked = "route_unconfirmed"
                continue
            }
            val outputs = initial.outputs
            if (outputs.isEmpty()) { blocked = "no_a2dp_output"; continue }
            for (output in outputs) task.log("volume.route_confirmed", output) {
                number("route_revision", revision); number("proxy_generation", initial.connected.generation)
                number("outputs", outputs.size); number("lookup_polls", lookups)
                number("lookup_ms", SystemClock.elapsedRealtime() - task.started)
            }
            if (task.editAddress?.let { it !in outputs } == true) return unused("edited_device_not_routed")
            task.outputs = outputs
            if (!work.needed(outputs)) return unused("no_routed_preference")

            // The behavior API is shared: any member of this confirmed set can address it.
            val address = outputs.first()
            val proofCurrent = {
                mode.requested && binder === Shizuku.getBinder() && repository.volumeConnectionsCurrent(initial.connected)
            }
            var behavior: VolumeBehavior? = null
            var reads = 0
            var setter = 0
            return AbsoluteVolumeCheck(SystemClock::elapsedRealtime, ::delay).run(
                outputs, {
                    work.current(task) && revision == work.routeRevision && proofCurrent() && work.needed(outputs)
                },
                { route(task, repository, service, revision)?.outputs },
                { withContext(worker) { service.read(address) }.also { observed ->
                    reads++
                    if (observed != behavior) {
                        task.log("volume.behavior_observed", address) { choice("behavior", observed); number("read", reads) }
                        behavior = observed
                    }
                } },
                { deadline ->
                    val hint = activation
                    work.submit(task, outputs, deadline, revision, worker,
                        ready = { mode.requested && AbsoluteVolumeAudio.ready() && StatusNotifications.nearby(app) },
                        route = { readRoute(repository, service)?.confirmed(hint) },
                        proofCurrent = proofCurrent,
                        disable = {
                            service.disable(address) { requested, started, error ->
                                task.setterReceipt(address, revision, ++setter, requested, started, error)
                            }
                        })
                },
            ).also { result ->
                task.log("volume.behavior_check_finished", address) {
                    number("reads", reads); number("writes", result.writes)
                    choice("final_behavior", result.finalBehavior); code("reason", result.reason)
                }
            }
        }
        val reason = if (work.current(task)) blocked else "invalidated"
        task.log("volume.route_wait_ended") { number("lookup_polls", lookups); code("reason", reason) }
        return unused(reason)
    }

    private data class RouteEvidence(val routed: Set<String?>, val connected: BluetoothRepository.VolumeConnections) {
        fun confirmed(hint: Activation?): Set<String>? {
            // Some activation paths broadcast before the AudioService handoff. Allow it to
            // settle without treating a single Bluetooth pointer as AudioPolicy's route.
            // An explicit removal can lead AudioPolicy's port update (BECOMING_NOISY).
            // Time passing isn't evidence that the old route has returned.
            val switching = hint?.takeIf {
                if (it.address == null) !it.removalConfirmed
                else SystemClock.elapsedRealtime() - it.observedAt < ActivationHandoff
            }
            if (switching != null && routed.isNotEmpty() && switching.address !in routed) return null
            return confirmedA2dpOutputs(routed, connected.addresses)
        }
    }

    private fun readRoute(repository: BluetoothRepository, audio: AbsoluteVolumeAudio): RouteEvidence? {
        val connected = repository.volumeConnections() ?: return null
        return RouteEvidence(audio.routedA2dp(), connected)
    }

    private data class ConfirmedRoute(val outputs: Set<String>, val connected: BluetoothRepository.VolumeConnections)

    private suspend fun route(
        task: Window, repository: BluetoothRepository, audio: AbsoluteVolumeAudio, revision: Long,
        deadline: Long = task.deadline,
    ): ConfirmedRoute? {
        val read = withContext(worker) { readRoute(repository, audio) }
        if (!work.current(task) || SystemClock.elapsedRealtime() > deadline) return null
        val evidence = read?.takeIf { repository.volumeConnectionsCurrent(it.connected) }
        val hint = activation
        val outputs = evidence?.confirmed(hint)
        if (!work.recordRoute(evidence?.routed, revision, outputs) || evidence == null || outputs == null) return null
        if (outputs.isEmpty() && hint != null && hint.address == null && !hint.removalConfirmed)
            activation = hint.copy(removalConfirmed = true)
        return ConfirmedRoute(outputs, evidence.connected)
    }

    private fun Window.setterReceipt(address: String, revision: Long, setter: Int, requested: Int, started: Long, error: Throwable?) {
        val ended = SystemClock.elapsedRealtime()
        log(if (error == null) "volume.setter_returned" else "volume.setter_failed", address) {
            number("setter", setter); number("route_revision", revision); number("call_elapsed_ms", started)
            number("duration_ms", ended - started); number("requested_behavior", requested)
            code("backend", "shizuku_audio_service")
            if (error != null) failure(error)
        }
    }

    private fun report(task: Window, reason: String, result: AbsoluteVolumeCheck.Result? = null) {
        task.log("volume.window_finished") {
            code("trigger", task.reason)
            number("duration_ms", SystemClock.elapsedRealtime() - task.started)
            number("outputs", task.outputs?.size)
            number("writes", result?.writes)
            choice("final_behavior", result?.finalBehavior)
            code("reason", reason)
        }
    }

    private fun feedback(task: Window, result: AbsoluteVolumeCheck.Result?) {
        val feedbacks = enableFeedback.toMap()
        enableFeedback.clear()
        // Dispatch, cancellation and incomplete reads do not establish an unmet preference.
        if (result?.applicationFailed == true) {
            feedbacks.forEach { (address, notify) -> if (task.outputs?.contains(address) == true) notify(Notice.NOT_APPLIED) }
        }
    }

    private fun Window.log(stage: String, address: String? = editAddress, facts: DiagnosticFields.() -> Unit = {}) =
        RestoreTrace.event(app, null, "absolute_volume", stage, address) {
            number("window", id); number("edit", edit?.takeIf { it.address == address }?.id)
            facts()
        }

    private fun failure(stage: String, error: Throwable, task: Window? = null) {
        val cause = (error as? InvocationTargetException)?.targetException ?: error
        val edit = task?.edit
        RestoreTrace.failure(app, null, "absolute_volume", stage, cause, edit?.address) {
            if (task != null) { number("window", task.id); number("edit", edit?.id) }
        }
    }

    private fun unused(reason: String) = AbsoluteVolumeCheck.Result(reason, emptyList())

    companion object {
        private const val LookupBudget = 2_150L
        private const val ActivationHandoff = 650L
        private val LookupPoints = longArrayOf(0, 100, 300, 650, 1200, 2000)
        private const val StreamDevicesChanged = "android.media.STREAM_DEVICES_CHANGED_ACTION"
        private const val StreamType = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val PreviousStreamDevices = "android.media.EXTRA_PREV_VOLUME_STREAM_DEVICES"
        private const val StreamDevices = "android.media.EXTRA_VOLUME_STREAM_DEVICES"
        private const val A2dpOutputTypes = 0x380 // A2DP, A2DP headphones, A2DP speaker in AOSP 13 AudioSystem.
        @Volatile private var instance: AbsoluteVolumeControl? = null

        fun get(context: Context): AbsoluteVolumeControl =
            instance ?: AbsoluteVolumeControl(context.applicationContext).also {
                instance = it
                it.start()
            }

        fun observeBluetooth(intent: Intent) {
            instance?.bluetoothEvent(intent)
        }

        // Null means unknown; registration must not interpret a read failure as an empty set.
        fun presencePreferences(context: Context): Set<String>? =
            if (ShizukuSelection(context).requested)
                instance?.preferences?.value?.saved else emptySet()

        private fun Intent.deviceAddress() = ProfileStore.address(
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)?.address)
    }
}
