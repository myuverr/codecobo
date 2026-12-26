// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.platform.StoredSession
import java.util.concurrent.CancellationException
import java.util.function.BooleanSupplier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreEngineTest {
    private val device = FakeDevice()
    private var current = true
    private val runtimeCurrent = BooleanSupplier { current }
    private val revision = 3L
    private var session = StoredSession("AA:BB:CC:DD:EE:FF", connected = true, generation = 4)

    private fun claim(): Boolean {
        if (!session.pending(revision)) return false
        session = session.handled(revision)
        return true
    }

    private fun restore(pause: RestoreEngine.Pause = RestoreEngine.Pause {}): RestoreEngine.Result {
        device.clock.afterWait = { pause.await() }
        return RestoreEngine(pause, device.clock.engine).restore(aac48Request, device, ::claim, runtimeCurrent) { current }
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
            val result = RestoreEngine({}, host.clock.engine).restore(target, host, { true }, runtimeCurrent) { true }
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
        val result = RestoreEngine({}, host.clock.engine).restore(target, host, ::claim, runtimeCurrent) { true }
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
        val result = RestoreEngine({}, host.clock.engine).restore(saved, host, ::claim, runtimeCurrent) { true }
        assertEquals(RestoreEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(saved.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))), host.writes)
    }

    @Test
    fun matchingOutputSettlesTheConnectionEvenIfOutputDriftsBeforeTheNextTrigger() {
        device.actual = aac48State

        assertEquals(RestoreEngine.Status.MATCHED, restore().status)
        assertFalse(session.pending(revision))
        device.actual = aac44State
        assertEquals(RestoreEngine.Status.CANCELLED, restore().status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun missingAssociationDoesNotAuthorizeBackgroundWrites() {
        device.isAssociated = false

        val result = restore()
        assertEquals(RestoreEngine.Status.FAILED, result.status)
        assertEquals(RestoreEngine.Reason.ASSOCIATION_MISSING, result.reason)
        assertFalse(session.pending(revision))
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun unsupportedSavedCombinationSettlesTheConnectionWithoutWriting() {
        device.capabilities = listOf(CodecCapability(CodecId.Legacy(1), 1, 1, 2))

        assertEquals(RestoreEngine.Status.FAILED, restore().status)
        assertFalse(session.pending(revision))
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun readinessWaitingIsBounded() {
        device.actual = null
        var waits = 0

        var readiness: RestoreEngine.Readiness? = null
        val host = object : RestoreEngine.Host by device {
            override fun readinessFinished(evidence: RestoreEngine.Readiness) { readiness = evidence }
        }
        val result = RestoreEngine({ assertTrue("Restore must stop waiting", ++waits <= 20) }, device.clock.engine)
            .restore(aac48Request, host, ::claim, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Status.FAILED, result.status)
        assertEquals(RestoreEngine.Reason.READINESS_TIMEOUT, result.reason)
        assertEquals(20, readiness?.polls)
        assertEquals(20, readiness?.incomplete)
        assertEquals(19, waits)
        assertFalse(session.pending(revision))
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun cancelledReadinessLeavesTheSameConnectionAvailableForTheNextTrigger() {
        device.actual = null

        assertEquals(RestoreEngine.Status.CANCELLED, restore { current = false }.status)
        assertTrue(session.pending(revision))
        assertTrue(device.writes.isEmpty())

        current = true
        device.actual = aac44State
        assertEquals(RestoreEngine.Status.VERIFIED, restore { device.actual = aac48State }.status)
        assertEquals(listOf(aac48Request), device.writes)
        assertFalse(session.pending(revision))
    }

    @Test
    fun cancellationDuringFinalWritePreparationDoesNotClaim() {
        device.beforeAuthorization = { current = false }

        assertEquals(RestoreEngine.Status.CANCELLED, restore().status)
        assertTrue(session.pending(revision))
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun cancelledSnapshotIsNotRetriedAndLeavesTheConnectionPending() {
        val host = object : RestoreEngine.Host by device {
            override fun snapshot(): RestoreEngine.Ready = throw CancellationException()
        }
        val result = RestoreEngine({ throw AssertionError("A cancelled snapshot must not be retried") }, device.clock.engine)
            .restore(aac48Request, host, ::claim, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Status.CANCELLED, result.status)
        assertTrue(session.pending(revision))
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun firstSetterDoesNotWaitForStorageAgainAfterTheClaimCommits() {
        var storageBusy = false
        device.afterDispatch = {
            storageBusy = false
            device.actual = aac48State
        }

        val result = RestoreEngine({}, device.clock.engine).restore(aac48Request, device, {
            claim().also { storageBusy = true }
        }, runtimeCurrent) {
            // If authorization queues another read now, Pause wins before that read returns.
            if (storageBusy) current = false
            current
        }

        assertEquals(RestoreEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(aac48Request), device.writes)
        assertFalse(session.pending(revision))
    }

    @Test
    fun disconnectDuringFinalWritePreparationLeavesTheConnectionPending() {
        device.connectedForWrite = false

        assertEquals(RestoreEngine.Status.CANCELLED, restore().status)
        assertTrue(session.pending(revision))
        assertTrue(device.writes.isEmpty())

        device.connectedForWrite = true
        assertEquals(RestoreEngine.Status.VERIFIED, restore { device.actual = aac48State }.status)
        assertEquals(listOf(aac48Request), device.writes)
        assertFalse(session.pending(revision))
    }

    @Test
    fun revocationWhilePersistingTheClaimPreventsTheWrite() {
        val result = RestoreEngine({}, device.clock.engine).restore(aac48Request, device, {
            claim().also { current = false }
        }, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Status.CANCELLED, result.status)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun anUncertainClaimIsNotRetriedAndNeverAuthorizesAWrite() {
        var calls = 0
        val result = RestoreEngine({}, device.clock.engine).restore(aac48Request, device, {
            ++calls
            error("Storage result unknown")
        }, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Status.CANCELLED, result.status)
        assertEquals(1, calls)
        assertTrue(device.writes.isEmpty())
    }

    @Test
    fun aSetterThatThrowsAfterDispatchIsNotCalledByTheNextTrigger() {
        device.afterDispatch = {
            assertFalse(session.pending(revision))
            error("Binder result unknown")
        }

        assertEquals(RestoreEngine.Status.FAILED, restore().status)
        assertFalse(session.pending(revision))
        assertEquals(RestoreEngine.Status.CANCELLED, restore().status)
        assertEquals(listOf(aac48Request), device.writes)
    }

    @Test
    fun lhdcTagCorrectionReusesTheClaimAcrossSetterStages() {
        val target = prepareLhdcTagCorrection()

        val result = RestoreEngine({}, device.clock.engine).restore(target, device, ::claim, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Status.VERIFIED, result.status)
        assertEquals(listOf(0x4000L, 0x8000L), device.writes.map { it.lhdcQuality?.tag })
        assertFalse(session.pending(revision))
    }

    @Test
    fun lhdcSecondSetterRejectsARevisionInvalidatedDuringWritePreparation() {
        val target = prepareLhdcTagCorrection()
        var revisionCurrent = true
        device.beforeAuthorization = { if (device.writes.isNotEmpty()) revisionCurrent = false }

        val result = RestoreEngine({}, device.clock.engine).restore(target, device, ::claim, runtimeCurrent) { revisionCurrent }

        assertEquals(RestoreEngine.Status.CANCELLED, result.status)
        assertEquals(listOf(0x4000L), device.writes.map { it.lhdcQuality?.tag })
        assertFalse(session.pending(revision))
    }

    @Test
    fun lhdcDisconnectDuringSecondWritePreparationDoesNotUndoTheFirstClaim() {
        val target = prepareLhdcTagCorrection()
        device.beforeAuthorization = { if (device.writes.isNotEmpty()) device.connectedForWrite = false }

        val result = RestoreEngine({}, device.clock.engine).restore(target, device, ::claim, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Status.CANCELLED, result.status)
        assertEquals(listOf(0x4000L), device.writes.map { it.lhdcQuality?.tag })
        assertFalse(session.pending(revision))
    }

    @Test
    fun aSkippedLhdcFollowUpRetainsTheFirstObservationWithoutClaimingVerification() {
        val target = prepareLhdcTagCorrection()
        val host = object : RestoreEngine.Host by device {
            override fun operation(authorize: () -> Boolean, onWriteDisconnected: () -> Unit): ApplyEngine.Device {
                val operation = device.operation(authorize, onWriteDisconnected)
                return object : ApplyEngine.Device by operation {
                    override fun write(request: CodecRequest, mode: ApplyEngine.Mode) =
                        if (device.writes.isEmpty()) operation.write(request, mode) else null
                }
            }
        }

        val result = RestoreEngine({}, device.clock.engine).restore(target, host, ::claim, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Status.UNVERIFIED, result.status)
        assertEquals(RestoreEngine.Reason.NO_WRITE, result.reason)
        assertNull(result.actual)
        assertEquals(device.actual, result.qualityObservation)
        assertEquals(listOf(0x4000L), device.writes.map { it.lhdcQuality?.tag })
        assertFalse(session.pending(revision))
    }

    @Test
    fun missingV5TagIsNotAWriteOrAVerificationObservation() {
        val id = CodecId.Legacy(19)
        val ready = CodecState(id, 2, 1, 2, systemName = "LHDC V5")
        device.actual = ready
        device.capabilities = listOf(CodecCapability(id, 2, 1, 2, systemName = "LHDC V5"))
        val target = CodecRequest(id, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6))

        val result = RestoreEngine({}, device.clock.engine).restore(target, device, ::claim, runtimeCurrent) { current }

        assertEquals(RestoreEngine.Reason.LHDC_TAG_UNAVAILABLE, result.reason)
        assertEquals(RestoreEngine.Status.UNVERIFIED, result.status)
        assertEquals(null, result.actual)
        assertEquals(ready, result.qualityObservation)
        assertTrue(device.writes.isEmpty())
        assertFalse(session.pending(revision))
    }

    private fun prepareLhdcTagCorrection(): CodecRequest {
        val id = CodecId.Legacy(19)
        val target = CodecRequest(id, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x4000))
        device.capabilities = listOf(CodecCapability(id, 2, 1, 2, systemName = "LHDC V5"))
        val switched = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x8009), systemName = "LHDC V5")
        device.afterDispatch = {
            device.actual = if (device.writes.size == 1) switched else switched.copy(specific = CodecSpecific(one = 0x8006))
        }
        return target
    }
}
