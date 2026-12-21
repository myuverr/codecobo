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
import org.junit.Test

class ProfileStoreRestoreFinalizationTest {
    @Test fun `an earlier connection or revision cannot overwrite the current quality`() {
        val rows = RestoreRows()
        assertEquals(RestoreFinalization.QUALITY_UPDATED, rows.finalize(observation()))
        assertEquals(0x28006L, rows.profile.quality)

        assertEquals(RestoreFinalization.NO_LONGER_CURRENT, rows.finalize(observation(0x4000), generation = 4L))
        assertEquals(RestoreFinalization.NO_LONGER_CURRENT, rows.finalize(observation(0x4000), revision = 5L))
        assertEquals(0x28006L, rows.profile.quality)
    }

    @Test fun `paused or disabled profiles are no longer eligible to finalize`() {
        val rows = RestoreRows()
        rows.state = RestoreState(paused = true)
        assertEquals(RestoreFinalization.NO_LONGER_CURRENT, rows.finalize(observation()))
        rows.state = RestoreState()
        rows.profile = rows.profile.copy(enabled = false)
        assertEquals(RestoreFinalization.NO_LONGER_CURRENT, rows.finalize(observation()))
        assertEquals(0x24006L, rows.profile.quality)
    }

    @Test fun `revocation during a quality write or facts snapshot aborts the transaction`() {
        val byWrite = RestoreRows()
        assertThrows(CancellationException::class.java) {
            byWrite.finalize(observation()) { byWrite.profile.quality == 0x24006L }
        }
        val bySnapshot = RestoreRows()
        assertThrows(CancellationException::class.java) {
            bySnapshot.finalize(observation()) { !bySnapshot.readSnapshotState }
        }
    }

    @Test fun `a manual mutation cannot return a publishable snapshot if eligibility expires while reading facts`() {
        val rows = RestoreRows()
        assertThrows(CancellationException::class.java) {
            rows.dao.manualMutation(eligible = { !rows.readSnapshotState }) { dao ->
                dao.put(rows.profile.copy(enabled = false))
                true
            }
        }
    }

    @Test fun `an ineligible manual mutation skips the write and can still load facts`() {
        val rows = RestoreRows()
        val (result, facts) = rows.dao.manualMutation<Unit>(eligible = { false }) {
            error("An ineligible request must not start a mutation")
        }
        assertNull(result)
        assertEquals(true, facts?.profile(address)?.enabled)
    }

    @Test fun `a current manual mutation supplies facts from after the write`() {
        val rows = RestoreRows()
        val (result, facts) = rows.dao.manualMutation(eligible = { true }) { dao ->
            dao.put(rows.profile.copy(enabled = false))
            true
        }
        assertEquals(true, result)
        assertEquals(false, facts?.profile(address)?.enabled)
    }

    @Test fun `unchanged quality does not reread known facts but still checks eligibility at the end`() {
        val rows = RestoreRows()
        val (result, facts) = rows.dao.completeCurrentRestore(
            address, 5L, 6L, observation(0x4000), needsFacts = false,
        ) { true }
        assertEquals(RestoreFinalization.ELIGIBLE, result)
        assertNull(facts)
        assertFalse(rows.readSnapshotState)

        var checks = 0
        assertThrows(CancellationException::class.java) {
            rows.finalize(observation(0x4000)) { ++checks == 1 }
        }
    }

    private fun observation(tag: Long = 0x8000) = CodecState(
        CodecId.Legacy(19), 2, 0, 0, CodecSpecific(one = tag or 3), "LHDC V5",
    )

    private class RestoreRows {
        var profile = checkNotNull(StoredProfile.from(address, "Headphones", "LHDC",
            CodecRequest(CodecId.Legacy(19), 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x4000)), true, 6L))
        var state = RestoreState()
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
                "put" -> { profile = args.single() as StoredProfile; Unit }
                else -> error("Unexpected finalization operation: ${method.name}")
            }
        } as ProfileDao

        fun finalize(actual: CodecState, generation: Long = 5L, revision: Long = 6L,
            eligible: BooleanSupplier = BooleanSupplier { true },
        ): RestoreFinalization = dao.completeCurrentRestore(address, generation, revision, actual, needsFacts = false, eligible).first
    }

    private companion object {
        const val address = "AA:BB:CC:DD:EE:FF"
    }
}
