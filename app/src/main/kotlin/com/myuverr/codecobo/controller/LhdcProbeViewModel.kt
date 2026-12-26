// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.WriteArbiter
import com.myuverr.codecobo.platform.BluetoothRuntime
import com.myuverr.codecobo.platform.CompanionAssociations
import com.myuverr.codecobo.platform.DiagnosticOperation
import com.myuverr.codecobo.platform.LhdcProbeReportStore
import java.util.concurrent.Executors

/** Configuration changes keep the run; finishing the Activity stops scanning and lets the worker drain. */
internal class LhdcProbeViewModel(private val app: Application) : AndroidViewModel(app) {
    data class Running(val phase: LhdcProbePhase, val stopping: Boolean = false) {
        val canCancel get() = !stopping && (phase == LhdcProbePhase.Preparing || phase is LhdcProbePhase.Scanning)
    }

    class Sheet(val address: String) {
        var clearing by mutableStateOf(false)
            internal set
        var outcome by mutableStateOf<LhdcProbeOutcome?>(null)
            internal set
        var error by mutableStateOf<String?>(null)
            internal set
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var run: LhdcProbeRun? = null
    var running by mutableStateOf<Running?>(null)
        private set
    var sheet by mutableStateOf<Sheet?>(null)
        private set

    fun open(address: String) {
        if (sheet == null && running == null) sheet = Sheet(address)
    }

    fun reconcileSelection(screen: ScreenState, devicesKnown: Boolean) {
        val address = sheet?.address ?: return
        val selected = screen.selectedAddress
        val selectionChanged = selected != address && (selected != null || devicesKnown)
        if (selectionChanged || devicesKnown && screen.devices.none { it.address == address }) sheet = null
    }

    fun closeSheet(owner: Sheet): Boolean {
        if (sheet !== owner || running != null) return false
        sheet = null
        return true
    }

    fun clear(owner: Sheet) {
        if (sheet !== owner || owner.clearing || running != null) return
        owner.clearing = true
        owner.error = null
        owner.outcome = null
        worker.execute {
            val cleared = try {
                LhdcProbeReportStore.get(app).clear(owner.address)
                true
            } catch (failure: RuntimeException) {
                Log.w("LhdcProbeViewModel", "Could not clear LHDC probe report", failure)
                false
            }
            main.post {
                if (cleared) clearListeners.forEach { it(owner.address) }
                else if (sheet === owner) owner.error = app.getString(R.string.probe_clear_failed)
                owner.clearing = false
            }
        }
    }

    fun start(owner: Sheet): Boolean {
        if (sheet !== owner || running != null || owner.clearing) return false
        val diagnostic = DiagnosticOperation(app, "lhdc_probe", owner.address)
        val lease = WriteArbiter.SHARED.probe() ?: run {
            diagnostic.event("probe.not_admitted") { code("reason", "write_lease_unavailable") }
            return false
        }
        val runtime = try {
            BluetoothRuntime.acquire(app) {}
        } catch (failure: RuntimeException) {
            lease.close()
            diagnostic.failure("probe.runtime_unavailable", failure)
            return false
        }
        val bluetooth = runtime.repository()
        val connection = bluetooth.connectionGeneration
        val address = owner.address
        val associations = CompanionAssociations(app)
        val task = LhdcProbeRun(
            ownsConnection = {
                lease.current() && bluetooth.connectionGeneration == connection
            },
            associated = {
                val nearby = bluetooth.hasPermission()
                val observed = if (nearby) associations.association(address) else null
                val associated = observed == CompanionAssociations.Observation.ASSOCIATED
                if (!associated) diagnostic.event("probe.association_unavailable") {
                    flag("nearby", nearby); choice("association", observed)
                }
                associated
            },
            diagnostic = diagnostic,
        )
        run = task
        diagnostic.event("probe.accepted") { number("generation", connection) }
        running = Running(LhdcProbePhase.Preparing)
        bluetooth.notifyChanged()
        worker.execute {
            var outcome = LhdcProbeOutcome(ProbeReportOutcome.INCOMPLETE, ProbeRestoreOutcome.NO_WRITE)
            try {
                val operation = bluetooth.operation(address, authorized = task::authorized,
                    setterDispatched = task::setterDispatched, onDisconnected = task::disconnected,
                    diagnostic = diagnostic, current = task::operationCurrent)
                var lastPhase: LhdcProbePhase = LhdcProbePhase.Preparing
                outcome = task.execute(operation, { bluetooth.read(address) }, { scan, begin ->
                    val revision = System.currentTimeMillis()
                    LhdcProbeReportStore.get(app).publish(address, revision, scan, begin).also { publication ->
                        diagnostic.event("probe.publication_returned") {
                            choice("result", publication); number("candidate_revision_ms", revision)
                        }
                    }
                }) { phase ->
                    if (phase != lastPhase) {
                        lastPhase = phase
                        main.post { running = running?.copy(phase = phase) }
                    }
                }
            } finally {
                task.lastSetter?.let { bluetooth.discardReportsBefore(address, it) }
                main.post {
                    run = null
                    running = null
                    if (sheet === owner) owner.outcome = outcome
                    lease.close()
                    bluetooth.notifyChanged()
                    runtime.close()
                }
            }
        }
        return true
    }

    fun cancel() {
        if (running?.canCancel == true && run?.cancel() == true) {
            running = running?.copy(stopping = true)
        }
    }

    override fun onCleared() {
        run?.cancel()
        // No interruption: Room may already have passed the publication point, or the worker may be restoring.
        worker.shutdown()
    }

    companion object {
        // Clear commits are process-wide even if the initiating sheet/Activity has gone away.
        private val clearListeners = mutableSetOf<(String) -> Unit>()

        fun observeClears(listener: (String) -> Unit): AutoCloseable {
            clearListeners += listener
            return AutoCloseable { clearListeners -= listener }
        }
    }
}
