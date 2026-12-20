// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.os.SystemClock
import java.util.UUID

private val diagnosticId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

internal fun isDiagnosticId(value: String): Boolean = diagnosticId.matches(value)

/** Observes a decision at its source; diagnostic I/O never participates in the decision. */
internal object RestoreTrace {
    val process = id()

    fun id(): String = UUID.randomUUID().toString()

    fun event(
        context: Context, id: String?, source: String, event: String, address: String? = null,
        facts: DiagnosticFields.() -> Unit = {},
    ) {
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        try {
            if (!eventName.matches(event) || !eventName.matches(source)) {
                DiagnosticJournal.captureFailed()
                return
            }
            val operation = id?.takeIf(::isDiagnosticId)
            DiagnosticJournal.append(context.applicationContext,
                DiagnosticEvent(wall, elapsed, process, operation, null, source, event, diagnosticFields(facts).encode()), address)
        } catch (_: RuntimeException) {
            // This boundary takes observations only. Even capture failure cannot enter business recovery.
            DiagnosticJournal.captureFailed()
        }
    }

    fun failure(
        context: Context, id: String?, source: String, event: String, error: Throwable, address: String? = null,
        facts: DiagnosticFields.() -> Unit = {},
    ) = event(context, id, source, event, address) {
        facts()
        failure(error)
    }

    private val eventName = Regex("[a-z][a-z0-9_.]{0,79}")
}

internal class DiagnosticOperation(
    context: Context,
    val source: String,
    private val address: String?,
    val id: String = RestoreTrace.id(),
) {
    private val context = context.applicationContext

    fun forDevice(address: String) = DiagnosticOperation(context, source, address, id)

    fun event(name: String, facts: DiagnosticFields.() -> Unit = {}) =
        RestoreTrace.event(context, id, source, name, address, facts)

    fun failure(name: String, error: Throwable, facts: DiagnosticFields.() -> Unit = {}) =
        RestoreTrace.failure(context, id, source, name, error, address, facts)
}

internal fun DiagnosticOperation.pauseRejected(paused: Boolean, reason: String) =
    event("restore.pause_not_persisted") { flag("paused", paused); code("reason", reason) }
