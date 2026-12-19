// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Owns received transport edges for the lifetime of the system-bound companion service. */
internal class CompanionPresence {
    enum class Transport { LEGACY, CLASSIC, LE }

    private val devices = mutableMapOf<Int, MutableMap<Transport, Boolean>>()

    data class Edge(val present: Boolean, val checkCodec: Boolean)

    fun record(id: Int, transport: Transport, appeared: Boolean): Edge? {
        val transports = devices.getOrPut(id) { mutableMapOf() }
        if (transports.put(transport, appeared) == appeared) return null
        val present = transports.values.any { it }
        // Classic disappearance can need a targeted A2DP check while LE keeps observation alive.
        return Edge(present, appeared || transport == Transport.CLASSIC || !present)
    }
}
