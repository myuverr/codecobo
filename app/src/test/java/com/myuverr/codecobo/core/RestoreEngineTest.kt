// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreEngineTest {
    private val device = FakeDevice()
    private var current = true

    private fun restore(pause: RestoreEngine.Pause = RestoreEngine.Pause {}): RestoreEngine.Result {
        device.clock.afterWait = { pause.await() }
        return RestoreEngine(pause, device.clock.engine).restore(aac48Request, device) { current }
    }

    @Test
    fun waitsForReadinessThenRestoresAndVerifies() {
        device.actual = null
        var waits = 0

        val result = restore {
            device.actual = if (++waits == 1) aac44State else aac48State
        }

        assertEquals(RestoreEngine.Status.VERIFIED, result.status)
        assertEquals(aac48State, result.actual)
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun restoresUnknownCodecsFromEitherIdDomain() {
        for (id in listOf(CodecId.Legacy(37), CodecId.Extended(0x7A_1234_5678L))) {
            val target = CodecRequest(id, 2, 1, 2)
            val host = FakeDevice(CodecState(id, 1, 1, 2)).apply {
                capabilities = listOf(CodecCapability(id, 3, 1, 2))
            }
            host.clock.afterWait = { host.actual = CodecState(id, 2, 1, 2) }
            val result = RestoreEngine({}, host.clock.engine).restore(target, host) { true }
            assertEquals(RestoreEngine.Status.VERIFIED, result.status)
            assertEquals(listOf(target), host.writes)
        }
    }

    @Test
    fun restoresTheKnownQualityCapturedAtSaveEvenIfCommonParametersAlreadyMatch() {
        val id = CodecId.Legacy(4)
        val generic = CodecRequest(id, 2)
        val final = CodecState(id, 2, 1, 2, CodecSpecific(one = 1002))
        val target = checkNotNull(CodecRules.confirmedRequest(generic, final))
        assertEquals(LdacQuality.CONNECTION, target.ldacPolicy)

        val host = FakeDevice(final.copy(specific = CodecSpecific())).apply {
            capabilities = listOf(CodecCapability(id, 2, 1, 2))
        }
        host.clock.afterWait = { host.actual = final }
        val result = RestoreEngine({}, host.clock.engine).restore(target, host) { true }
        assertEquals(RestoreEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(target), host.writes)
    }

    @Test
    fun restoresANameIdentifiedV5CodecUsingTheCurrentTag() {
        val id = CodecId.Legacy(19)
        val before = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x8009), systemName = "LHDC V5")
        val saved = CodecRequest(id, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x4000))
        val host = FakeDevice(before).apply {
            capabilities = listOf(CodecCapability(id, 2, 1, 2, systemName = "LHDC V5"))
        }

        host.clock.afterWait = { host.actual = before.copy(specific = CodecSpecific(one = 0x8006)) }
        val result = RestoreEngine({}, host.clock.engine).restore(saved, host) { true }
        assertEquals(RestoreEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(saved.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))), host.writes)
    }

    @Test
    fun matchingOutputDoesNotNeedAnotherWrite() {
        device.actual = aac48State

        assertEquals(RestoreEngine.Status.MATCHED, restore().status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun missingAssociationDoesNotAuthorizeBackgroundWrites() {
        device.isAssociated = false

        assertEquals(RestoreEngine.Status.FAILED, restore().status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun unsupportedSavedCombinationIsNotApplied() {
        device.capabilities = listOf(CodecCapability(CodecId.Legacy(1), 1, 1, 2))

        assertEquals(RestoreEngine.Status.FAILED, restore().status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun readinessWaitingIsBounded() {
        device.actual = null
        var waits = 0

        val result = restore {
            assertTrue("Restore must stop waiting", ++waits <= 20)
        }

        assertEquals(RestoreEngine.Status.FAILED, result.status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun expiredRestoreStopsWaitingWithoutWriting() {
        device.actual = null

        val result = restore { current = false }

        assertEquals(RestoreEngine.Status.CANCELLED, result.status)
        assertTrue(device.writes.isEmpty())
    }
}
