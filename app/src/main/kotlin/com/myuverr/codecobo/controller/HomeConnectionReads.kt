// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.OperationGate

/** Owns foreground read tickets and the local patience budget, not the Bluetooth registration. */
internal class HomeConnectionReads(
    private val scheduleDeadline: (Runnable) -> Unit,
    private val cancelDeadline: (Runnable) -> Unit,
    private val timedOut: () -> Unit,
) {
    private val gate = OperationGate()
    private var active: Long? = null
    private var deadline: Runnable? = null
    private var proxyWaitExpired = false

    val inProgress get() = active != null

    fun listStatus(lastRead: DeviceListStatus): DeviceListStatus = when {
        lastRead == DeviceListStatus.WAITING_FOR_PROXY ->
            if (proxyWaitExpired) DeviceListStatus.PROXY_TIMED_OUT else lastRead
        inProgress && !lastRead.known -> DeviceListStatus.READING
        else -> lastRead
    }

    fun start(retry: Boolean): Long? {
        // A user can join the sample already in flight; system events must get a newer sample.
        if (retry && inProgress) return null
        return gate.issue().also { active = it }
    }

    fun isCurrent(ticket: Long) = gate.isCurrent(ticket)

    fun finish(ticket: Long): Boolean {
        if (active != ticket) return false
        active = null
        return true
    }

    fun invalidate() {
        gate.invalidate()
        active = null
    }

    fun observeProxyWait(waiting: Boolean) {
        if (!waiting) {
            deadline?.let(cancelDeadline)
            deadline = null
            proxyWaitExpired = false
        } else if (deadline == null && !proxyWaitExpired) {
            val next = object : Runnable {
                override fun run() {
                    if (deadline !== this) return
                    deadline = null
                    proxyWaitExpired = true
                    timedOut()
                }
            }
            deadline = next
            scheduleDeadline(next)
        }
    }
}
