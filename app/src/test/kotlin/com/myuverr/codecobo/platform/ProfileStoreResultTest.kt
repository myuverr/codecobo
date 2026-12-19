// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcQuality
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.function.BooleanSupplier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStoreResultTest {
    @Test fun `an earlier connection or revision cannot overwrite the new result or quality`() {
        val rows = ResultRows()
        val observation = observation()
        assertTrue(rows.record("current result", observation))
        val savedResult = rows.result
        val savedQuality = rows.profile.quality
        assertTrue(savedResult!!.text.endsWith("\ncurrent result"))
        assertEquals(0x28006L, savedQuality)

        assertFalse(rows.record("old connection", observation(0x4000), generation = 4L))
        assertFalse(rows.record("old revision", observation(0x4000), revision = 5L))
        assertEquals(savedResult, rows.result)
        assertEquals(savedQuality, rows.profile.quality)
    }

    @Test fun `paused or disabled profiles reject a matching result`() {
        val rows = ResultRows()
        rows.state = RestoreState(paused = true)
        assertFalse(rows.record("paused", observation()))
        rows.state = RestoreState()
        rows.profile = rows.profile.copy(enabled = false)
        assertFalse(rows.record("disabled", observation()))
        assertNull(rows.result)
        assertEquals(0x24006L, rows.profile.quality)
    }

    @Test fun `invalidation during the write aborts the result transaction`() {
        val rows = ResultRows()
        // Simulate an expired runtime lease while Room is writing the result.
        val eligible = BooleanSupplier { rows.result == null }
        assertThrows(CancellationException::class.java) {
            rows.record("expired", observation(), eligible = eligible)
        }
    }

    @Test fun `invalidation during the facts snapshot aborts the result transaction`() {
        val rows = ResultRows()
        val eligible = BooleanSupplier { !rows.readSnapshotState }
        assertThrows(CancellationException::class.java) {
            rows.record("expired", observation(), eligible = eligible)
        }
    }

    @Test fun `a result with unchanged quality does not reread known facts`() {
        val rows = ResultRows()
        val (recorded, facts) = rows.dao.recordCurrentResult(
            address, 5L, 6L, "verified", observation(0x4000), needsFacts = false,
        ) { true }
        assertTrue(recorded)
        assertNull(facts)
        assertFalse(rows.readSnapshotState)
        assertTrue(rows.result!!.text.endsWith("\nverified"))
    }

    private fun observation(tag: Long = 0x8000) = CodecState(
        CodecId.Legacy(19), 2, 0, 0, CodecSpecific(one = tag or 3), "LHDC V5",
    )

    private class ResultRows {
        var profile = checkNotNull(StoredProfile.from(address, "Headphones", "LHDC",
            CodecRequest(CodecId.Legacy(19), 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x4000)), true, 6L))
        var state = RestoreState()
        var result: StoredResult? = null
        var readSnapshotState = false
            private set
        private var readingSnapshot = false
        private val session = StoredSession(address, connected = true, generation = 5L, attempted = 6L)
        val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, args ->
            when (method.name) {
                "profile" -> profile.takeIf { args.single() == it.address }
                "session" -> session.takeIf { args.single() == it.address }
                "profiles" -> listOf(profile).also { readingSnapshot = true }
                "state" -> state.also { if (readingSnapshot) readSnapshotState = true }
                "put" -> when (val row = args.single()) {
                    is StoredProfile -> profile = row
                    is StoredResult -> result = row
                    else -> error("Unexpected result write: $row")
                }
                else -> error("Unexpected result operation: ${method.name}")
            }
        } as ProfileDao

        fun record(message: String, actual: CodecState, generation: Long = 5L, revision: Long = 6L,
            eligible: BooleanSupplier = BooleanSupplier { true },
        ): Boolean = dao.recordCurrentResult(address, generation, revision, message, actual, needsFacts = false, eligible).first
    }

    private companion object {
        const val address = "AA:BB:CC:DD:EE:FF"
    }
}
