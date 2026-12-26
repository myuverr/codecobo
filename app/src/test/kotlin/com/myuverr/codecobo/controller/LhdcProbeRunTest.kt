// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcProbeScan
import com.myuverr.codecobo.core.TestPendingWrite
import com.myuverr.codecobo.core.VerificationClock
import com.myuverr.codecobo.core.WriteArbiter
import com.myuverr.codecobo.platform.BluetoothRepository.Snapshot
import com.myuverr.codecobo.core.ProbePublication as Publication
import org.junit.Assert.*
import org.junit.Test

class LhdcProbeRunTest {
    @Test fun scanProgressUsesTheActualTargetsAndPlanChannelVariation() {
        for (channels in listOf(2, 1 or 2)) {
            val rig = Rig(lhdcChannels = channels)
            rig.execute { _, _ -> Publication.PUBLISHED }
            val scanning = rig.phases.filterIsInstance<LhdcProbePhase.Scanning>()
            assertTrue(scanning.isNotEmpty())
            assertEquals(0, scanning.first().covered)
            assertEquals(scanning.first().planned, scanning.last().covered)
            val attempted = rig.writes.dropLast(1).map { it.copy(lhdcQuality = it.lhdcQuality?.copy(tag = null)) }
            assertEquals(attempted.toSet(), scanning.map { it.target.request() }.toSet())
            assertTrue(scanning.all { it.showChannel == (channels == 3) })
            assertEquals(LhdcProbePhase.Restoring, rig.phases.last())
        }
    }

    @Test fun cancellingInFlightStopsScanningButRestoresKnownOriginalQualityUnderTheSameLease() {
        val rig = Rig()
        rig.afterSetter = { if (rig.writes.size == 1) assertTrue(rig.task.cancel()) }
        val outcome = rig.execute { _, _ -> error("Cancelled scans must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.CANCELLED, ProbeRestoreOutcome.VERIFIED), outcome)
        assertEquals(2, rig.writes.size)
        assertEquals(rig.originRequest, rig.writes.last())
        assertEquals(rig.origin, rig.actual)
        assertEquals(LhdcProbePhase.Restoring, rig.phases.last())
        assertTrue(rig.lease.current())
    }

    @Test fun cancellationBetweenAdmissionAndDispatchDoesNotRestoreAnUnchangedOutput() {
        val rig = Rig()
        rig.afterAdmission = { assertTrue(rig.task.cancel()) }
        val result = rig.execute { _, _ -> error("Cancelled scans must not publish") }
        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.CANCELLED, ProbeRestoreOutcome.NO_WRITE), result)
        assertTrue(rig.writes.isEmpty())
        assertNull(rig.task.lastSetter)
    }

    @Test fun cancellationBeforeTheFirstDispatchedSetterChangesOutputDoesNotVerifyRestoration() {
        val rig = Rig()
        var lateOutput: CodecState? = null
        rig.outputFor = { request ->
            if (request != rig.originRequest) lateOutput = rig.stateOf(request)
            rig.origin
        }
        rig.afterSetter = { if (rig.writes.size == 1) assertTrue(rig.task.cancel()) }

        val outcome = rig.execute { _, _ -> error("Cancelled scans must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.CANCELLED, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(2, rig.writes.size)
        assertEquals(rig.originRequest, rig.writes.last())
        assertNotNull(lateOutput)
        assertTrue(rig.lease.current())
    }

    @Test fun cancellationWithOriginAtTheRestoreSetterDoesNotVerifyAnEarlierDeviation() {
        val rig = Rig()
        rig.afterSetter = { if (rig.writes.size == 1) assertTrue(rig.task.cancel()) }
        rig.beforeSetter = { request ->
            if (request == rig.originRequest) {
                assertEquals(rig.stateOf(rig.writes.single()), rig.actual)
                rig.actual = rig.origin
            }
        }

        val outcome = rig.execute { _, _ -> error("Cancelled scans must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.CANCELLED, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(2, rig.writes.size)
        assertEquals(rig.originRequest, rig.writes.last())
    }

    @Test fun anEarlierDeviationIsNotProofWhenTheRestoreSetterHadNoCurrentObservation() {
        val rig = Rig()
        rig.afterSetter = { if (rig.writes.size == 1) assertTrue(rig.task.cancel()) }
        rig.setterObservation = { request ->
            if (request == rig.originRequest) null else rig.actual
        }

        val outcome = rig.execute { _, _ -> error("Cancelled scans must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.CANCELLED, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(2, rig.writes.size)
        assertEquals(rig.originRequest, rig.writes.last())
        assertEquals(rig.origin, rig.actual)
    }

    @Test fun aThrowingSetterWithoutCredibleDeviationDoesNotVerifyRestoration() {
        val rig = Rig()
        rig.outputFor = { request ->
            if (request == rig.originRequest) rig.origin else CodecState(rig.origin.id, 0, 0, 0, CodecSpecific())
        }
        rig.afterSetter = { if (rig.writes.size == 1) throw SecurityException("reported setter failure") }

        val outcome = rig.execute { _, _ -> error("A failed scan must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.INCOMPLETE, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(2, rig.writes.size)
        assertEquals(rig.originRequest, rig.writes.last())
    }

    @Test fun anExhaustedScanThatStayedAtTheOriginCanVerifyRestoration() {
        val rig = Rig()
        rig.outputFor = { rig.origin }

        val outcome = rig.execute { scan, begin ->
            assertTrue(scan.canPublish(hasPrevious = true))
            assertTrue(begin())
            Publication.PUBLISHED
        }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.PUBLISHED, ProbeRestoreOutcome.VERIFIED), outcome)
        assertEquals(10, rig.writes.size)
    }

    @Test fun cancellationAtTransactionCallbackDoesNotReplaceThePreviousReport() {
        val rig = Rig()
        var generation = "previous"
        val outcome = rig.execute { scan, begin ->
            assertTrue(scan.canPublish(hasPrevious = true))
            assertTrue(rig.task.cancel())
            if (begin()) {
                generation = "new"
                Publication.PUBLISHED
            } else Publication.NOT_CURRENT
        }

        assertEquals("previous", generation)
        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.CANCELLED, ProbeRestoreOutcome.VERIFIED), outcome)
    }

    @Test fun cancellationOrConnectionLossAfterFirstMutationCannotRevokeTheReport() {
        val rig = Rig()
        val outcome = rig.execute { _, begin ->
            assertTrue(begin())
            assertFalse(rig.task.cancel())
            rig.ownsConnection = false
            Publication.PUBLISHED
        }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.PUBLISHED, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(9, rig.writes.size)
        assertFalse(rig.writes.any { it == rig.originRequest })
    }

    @Test fun authorizationLostDuringScanPreventsPublicationAndRestorationWrites() {
        val rig = Rig()
        rig.afterSetter = { rig.associated = false }
        val outcome = rig.execute { _, _ -> error("Lost authority must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.INCOMPLETE, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(1, rig.writes.size)
    }

    @Test fun authorizationLostAtPublicationPreventsTheReportAndRestoration() {
        val rig = Rig()

        val outcome = rig.execute { _, begin ->
            rig.associated = false
            assertFalse(begin())
            Publication.NOT_CURRENT
        }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.INCOMPLETE, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(9, rig.writes.size)
    }

    @Test fun observedDisconnectCannotBeUndoneByAReconnectBeforeTheGenerationBroadcast() {
        val rig = Rig()
        rig.afterSetter = { rig.task.disconnected() }
        val outcome = rig.execute { _, _ -> error("Disconnected scans must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.INCOMPLETE, ProbeRestoreOutcome.UNVERIFIED), outcome)
        assertEquals(1, rig.writes.size)
    }

    @Test fun aSetterThatThrowsAfterChangingOutputStillTriggersOneRestoration() {
        val rig = Rig()
        rig.afterSetter = { if (rig.writes.size == 1) throw SecurityException("reported setter failure") }
        val outcome = rig.execute { _, _ -> error("A failed scan must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.INCOMPLETE, ProbeRestoreOutcome.VERIFIED), outcome)
        assertEquals(2, rig.writes.size)
        assertEquals(rig.originRequest, rig.writes.last())
    }

    @Test fun aDisplayOnlyStartingSnapshotMakesNoWrites() {
        val rig = Rig(lastKnown = true)
        val outcome = rig.execute { _, _ -> error("A stale origin must not publish") }

        assertEquals(LhdcProbeOutcome(ProbeReportOutcome.INCOMPLETE, ProbeRestoreOutcome.NO_WRITE), outcome)
        assertTrue(rig.writes.isEmpty())
    }

    private class Rig(private val lastKnown: Boolean = false, private val lhdcChannels: Int = 2) {
        private val arbiter = WriteArbiter()
        val lease = checkNotNull(arbiter.probe())
        private val clock = VerificationClock()
        private val ldac = CodecId.Legacy(4)
        private val lhdc = CodecId.Extended(0x4C33053AFFL)
        val originRequest = CodecRequest(ldac, 2, 1, 2, ldacPolicy = LdacQuality.CONNECTION)
        val origin = stateOf(originRequest)
        var actual = origin
        var ownsConnection = true
        var associated = true
        val writes = mutableListOf<CodecRequest>()
        val phases = mutableListOf<LhdcProbePhase>()
        var outputFor: (CodecRequest) -> CodecState = ::stateOf
        var beforeSetter: (CodecRequest) -> Unit = {}
        var setterObservation: (CodecRequest) -> CodecState? = { actual }
        var afterAdmission: () -> Unit = {}
        var afterSetter: () -> Unit = {}
        val task = LhdcProbeRun({ ownsConnection && lease.current() }, { associated }, clock.engine)
        private val device = object : ApplyEngine.ReadableDevice {
            override fun connected() = task.operationCurrent()
            override fun read() = actual
            override fun write(request: CodecRequest, mode: ApplyEngine.Mode): ApplyEngine.PendingWrite? {
                if (!task.authorized()) return null
                afterAdmission()
                if (!task.operationCurrent()) return null
                beforeSetter(request)
                val before = setterObservation(request)
                task.setterDispatched(clock.now)
                writes += request
                actual = outputFor(request)
                afterSetter()
                return TestPendingWrite(request, before, clock, direct = ::read)
            }
        }

        fun execute(publish: (LhdcProbeScan, () -> Boolean) -> Publication) = task.execute(device, {
            Snapshot(origin, listOf(CodecCapability(ldac, 2, 1, 2), CodecCapability(lhdc, 2, 1, lhdcChannels)), lastKnown)
        }, publish) { phases += it }

        fun stateOf(request: CodecRequest) = with(request) {
            CodecState(id, sampleRate, bitsPerSample, channelMode,
                CodecSpecific(one = ldacPolicy?.code ?: lhdcQuality?.encodedWord() ?: 0L))
        }
    }
}
