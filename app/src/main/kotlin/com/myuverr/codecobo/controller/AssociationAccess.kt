// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.R
import java.util.concurrent.atomic.AtomicReference

/** Shares association work on main without owning an audio write or profile transaction. */
internal class AssociationAccess(private val requestFinished: () -> Unit) {
    enum class Stop(val message: Int) {
        ASSOCIATION_MISSING(R.string.controller_association_missing),
        PREFLIGHT_FAILED(R.string.controller_preflight_failed),
        SHIZUKU_UNAVAILABLE(R.string.notice_shizuku_unavailable),
        ASSOCIATION_FAILED(R.string.controller_association_failed),
        ASSOCIATION_START_FAILED(R.string.controller_association_start_failed),
        ASSOCIATION_CANCELLED(R.string.controller_association_cancelled),
        AUTOMATIC_PAUSED(R.string.controller_association_cancelled),
        TIMED_OUT(R.string.controller_save_timeout),
        INTERRUPTED(R.string.controller_association_failed),
    }

    interface Attempt {
        fun inspect(result: (Boolean?, String) -> Unit)
        fun request(owner: Request, finish: (Stop?, String) -> Unit)
    }

    class Client(
        val address: String,
        val useShizuku: Boolean,
        val attempt: Attempt,
        val current: () -> Boolean,
        val canRequest: () -> Boolean,
        val canDispatch: () -> Boolean,
        val automaticConsent: (((Stop?) -> Unit) -> Unit)?,
        val onRequesting: (starting: Boolean) -> Unit,
        val onAuthorized: (requested: Boolean) -> Unit,
        val onStopped: (Stop, String) -> Unit,
    )

    class Request(first: Client) {
        val address = first.address
        val useShizuku = first.useShizuku
        // Only the final dispatch claim races retirement on the Shizuku worker.
        private enum class Dispatch { PREPARING, HANDED_OFF, CLOSED }
        private val dispatch = AtomicReference(Dispatch.PREPARING)
        @Volatile var clients = listOf(first)
        @Volatile var approvedHome: Client? = null
        var takeOverPreferenceRead: (() -> Unit)? = null
        var requested = false
        var clearTimeout: (() -> Unit)? = null

        fun matches(client: Client) = address == client.address && useShizuku == client.useShizuku
        fun preferred(): Client? = clients.lastOrNull { it.current() }
        val open get() = dispatch.get() != Dispatch.CLOSED
        private fun approved(client: Client) = client.automaticConsent == null || client === approvedHome
        fun dispatcher() = clients.lastOrNull { approved(it) && it.current() && it.canRequest() }
        fun canRequest() = open && dispatcher() != null
        private fun dispatchAllowed() = clients.any { approved(it) && it.canDispatch() }
        fun canDispatch() = dispatch.get() == Dispatch.PREPARING && dispatchAllowed()
        fun tryDispatch(): Boolean {
            if (!dispatch.compareAndSet(Dispatch.PREPARING, Dispatch.HANDED_OFF)) return false
            // Recheck eligibility after claiming the turn, immediately before the platform call.
            if (dispatchAllowed()) return true
            dispatch.compareAndSet(Dispatch.HANDED_OFF, Dispatch.PREPARING)
            return false
        }
        fun retire() = dispatch.compareAndSet(Dispatch.PREPARING, Dispatch.CLOSED)
        fun close() {
            dispatch.set(Dispatch.CLOSED)
            clearTimeout?.invoke()
        }
    }

    private var request: Request? = null
    // Only the controller's single live save/probe/restore transaction can wait for another address.
    private var waitingReal: Client? = null
    val requesting get() = request != null

    fun ensure(client: Client) {
        if (!client.current()) return
        val active = request
        when {
            active == null -> inspectBeforeRequest(Request(client).also { request = it })
            active.matches(client) -> {
                active.clients = active.clients.filter { it.current() } + client
                if (active.requested) client.onRequesting(false) else if (client.automaticConsent == null && client.canRequest()) {
                    val takeOver = active.takeOverPreferenceRead
                    active.takeOverPreferenceRead = null
                    takeOver?.invoke()
                }
            }
            client.automaticConsent != null -> client.onStopped(Stop.INTERRUPTED, "")
            else -> {
                waitingReal = client
                if (!active.canRequest() && active.retire()) finish(active, Stop.INTERRUPTED)
            }
        }
    }

    private fun inspectBeforeRequest(owner: Request) = inspect(owner) { observer, associated ->
        if (associated) finish(owner, null) else {
            val automaticConsent = observer.automaticConsent
            if (automaticConsent == null) {
                if (owner.canRequest()) dispatch(owner) else finish(owner, Stop.ASSOCIATION_MISSING)
            } else {
                // A real request can take over a suspended preference read, not its old absence observation.
                owner.takeOverPreferenceRead = {
                    inspect(owner) { _, linked -> if (linked) finish(owner, null) else dispatch(owner) }
                }
                automaticConsent { stop ->
                    if (request === owner && owner.takeOverPreferenceRead != null) {
                        owner.takeOverPreferenceRead = null
                        if (stop != null) finish(owner, stop) else {
                            owner.approvedHome = observer
                            dispatch(owner)
                        }
                    }
                }
            }
        }
    }

    private fun dispatch(owner: Request) {
        val initiator = owner.dispatcher()
        if (initiator == null) {
            finish(owner, Stop.INTERRUPTED)
            return
        }
        owner.requested = true
        owner.clients.forEach { if (it.current()) it.onRequesting(it === initiator) }
        var returned = false
        initiator.attempt.request(owner) { failure, detail ->
            if (request === owner && !returned) {
                returned = true
                owner.clearTimeout?.invoke()
                owner.clearTimeout = null
                if (failure != null) finish(owner, failure, detail) else inspect(owner) { _, associated ->
                    finish(owner, if (associated) null else Stop.ASSOCIATION_MISSING, detail)
                }
            }
        }
    }

    private fun inspect(owner: Request, result: (Client, Boolean) -> Unit) {
        val observer = owner.preferred()
        if (observer == null) {
            finish(owner, Stop.INTERRUPTED)
            return
        }
        observer.attempt.inspect { associated, detail ->
            if (request === owner) {
                // In particular, a library request can outlive the connection-bound Home read it joined.
                if (owner.preferred() !== observer) inspect(owner, result)
                else if (associated == null) finish(owner, Stop.PREFLIGHT_FAILED, detail)
                else result(observer, associated)
            }
        }
    }

    private fun finish(owner: Request, stop: Stop?, detail: String = "") {
        if (request !== owner) return
        owner.close()
        request = null
        val next = waitingReal
        waitingReal = null
        if (next != null) ensure(next)
        for (client in owner.clients) if (client.current()) {
            if (stop == null) client.onAuthorized(owner.requested) else client.onStopped(stop, detail)
        }
        requestFinished()
    }

    fun clearRequest() {
        request?.close()
        request = null
        waitingReal = null
    }
}
