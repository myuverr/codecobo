// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.atomic.AtomicLong

/** Invalidates work across device, mode, and lifecycle changes. */
class OperationGate {
    private val generation = AtomicLong()

    fun issue(): Long = generation.incrementAndGet()

    fun invalidate() {
        generation.incrementAndGet()
    }

    fun isCurrent(token: Long): Boolean = generation.get() == token
}
