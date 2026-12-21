// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import java.lang.reflect.Proxy
import java.util.function.BooleanSupplier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStoreConnectionTest {
    @Test fun `an absence from before a newer connection cannot consume its pending session`() {
        val rows = ConnectionRows()
        val observed = rows.connect(HEADPHONES)
        rows.disconnect(HEADPHONES)
        val other = rows.connect(SPEAKER)
        val reconnected = rows.connect(HEADPHONES)

        rows.absence(observed)

        assertEquals(reconnected, rows.sessions[HEADPHONES])
        assertTrue(rows.sessions.getValue(HEADPHONES).pending(revision = 1))
        assertEquals(other, rows.sessions[SPEAKER])
        assertEquals(reconnected.generation, rows.state.generation)
    }

    @Test fun `a duplicate broadcast preserves the observed session but a later reconnection earns a new one`() {
        val rows = ConnectionRows()
        val observed = rows.connect(HEADPHONES)
        assertEquals(observed, rows.connect(HEADPHONES))

        rows.absence(observed)
        val disconnected = rows.sessions.getValue(HEADPHONES)
        val reconnected = rows.connect(HEADPHONES)

        assertFalse(disconnected.connected)
        assertEquals(observed.generation + 1, disconnected.generation)
        assertEquals(disconnected.generation + 1, reconnected.generation)
        assertTrue(reconnected.pending(revision = 1))
    }

    @Test fun `an inference does not recreate a removed session or rewrite an already disconnected one`() {
        val rows = ConnectionRows()
        val observed = rows.connect(HEADPHONES)
        val disconnected = rows.disconnect(HEADPHONES)
        rows.absence(observed)
        assertEquals(disconnected, rows.sessions[HEADPHONES])

        rows.sessions.clear()
        rows.absence(observed)
        assertNull(rows.sessions[HEADPHONES])
        assertEquals(disconnected.generation, rows.state.generation)
    }

    @Test fun `the same session does not authorize a disconnect after receipt invalidation`() {
        val rows = ConnectionRows()
        val observed = rows.connect(HEADPHONES)

        rows.absence(observed) { false }

        assertEquals(observed, rows.sessions[HEADPHONES])
        assertEquals(observed.generation, rows.state.generation)
    }

    private class ConnectionRows {
        var state = RestoreState()
        val sessions = mutableMapOf<String, StoredSession>()
        private val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, args ->
            when (method.name) {
                "session" -> sessions[args.single()]
                "state" -> state
                "put" -> when (val row = args.single()) {
                    is StoredSession -> { sessions[row.address] = row; Unit }
                    is RestoreState -> { state = row; Unit }
                    else -> error("Unexpected row: $row")
                }
                else -> error("Unexpected connection operation: ${method.name}")
            }
        } as ProfileDao

        fun connect(address: String) = record(address, connected = true)
        fun disconnect(address: String) = record(address, connected = false)

        private fun record(address: String, connected: Boolean): StoredSession {
            dao.recordConnection(address, connected) { true }
            return sessions.getValue(address)
        }

        fun absence(observed: StoredSession, eligible: BooleanSupplier = BooleanSupplier { true }) =
            dao.recordInferredDisconnect(observed, eligible)
    }

    private companion object {
        const val HEADPHONES = "AA:BB:CC:DD:EE:FF"
        const val SPEAKER = "00:11:22:33:44:55"
    }
}
