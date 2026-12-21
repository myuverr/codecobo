// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import androidx.annotation.MainThread
import java.util.concurrent.atomic.AtomicLong

/** Tracks visibility checks from worker and main, and serializes their effects with notification consent. */
internal class StatusNotificationChecks {
    data class Ticket(val epoch: Long, val order: Long)
    data class Refresh(val ticket: Ticket, val visibility: Result<Boolean>)

    private val started = AtomicLong()
    private var latestApplied = 0L // Only the main owner may advance this.

    fun begin(epoch: Long): Ticket = Ticket(epoch, started.incrementAndGet())

    fun read(epoch: Long, visible: () -> Boolean): Refresh {
        val ticket = begin(epoch)
        val visibility = try {
            Result.success(visible())
        } catch (error: RuntimeException) {
            Result.failure(error)
        }
        return Refresh(ticket, visibility)
    }

    @MainThread
    fun apply(ticket: Ticket, enabledEpoch: Long?, current: () -> Boolean, effect: () -> Boolean): Boolean {
        if (ticket.epoch != enabledEpoch || ticket.order <= latestApplied || !current()) return false
        // Issuing a check does not supersede a result: the newer check may never be eligible to act.
        latestApplied = ticket.order
        return effect()
    }

    @MainThread
    fun applyRefresh(
        refresh: Refresh,
        enabledEpoch: Long?,
        requestCurrent: () -> Boolean = { true },
        connectionCurrent: () -> Boolean = { true },
        allowed: (Long) -> Boolean,
        denied: () -> Unit,
        unavailable: (Throwable) -> Unit,
    ): Boolean = apply(refresh.ticket, enabledEpoch, {
        // An allowed observer reads current facts itself. A mutable failure still needs current request evidence.
        requestCurrent() && (refresh.visibility.getOrNull() == true || connectionCurrent())
    }) {
        val visible = refresh.visibility.getOrElse { error ->
            unavailable(error)
            return@apply false
        }
        if (visible) return@apply allowed(refresh.ticket.epoch)
        denied()
        false
    }
}
