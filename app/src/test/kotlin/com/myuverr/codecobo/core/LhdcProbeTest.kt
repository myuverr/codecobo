// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.*
import org.junit.Test

class LhdcProbeTest {
    private val v34 = CodecId.Extended(0x4C33053AFFL)
    private val v5 = CodecId.Extended(0x4C35053AFFL)

    @Test fun planUsesRealRowsAndKeepsRawCodecIdsDistinct() {
        val lowV34 = CodecId.Extended(0x33053AFFL)
        val first = CodecCapability(v34, 2, 2 or 0x100, 2)
        val plan = LhdcProbe.plan(listOf(first, first, CodecCapability(v34, 8, 4, 2),
            CodecCapability(lowV34, 2, 2, 2), CodecCapability(v5, 2, 2, 2),
            CodecCapability(CodecId.Extended(123L), 2, 2, 2, "LHDC"),
            CodecCapability(v5, 0, 2, 2)))
        assertEquals(37, plan.size)
        assertEquals(setOf(group(v34, 2), group(v34, 8, 4), group(lowV34, 2), group(v5, 2)),
            plan.map { it.group }.toSet())
        assertEquals((0..7).toSet() + 9, plan.filter { it.group.id == v34 }.map { it.level }.toSet())
        assertEquals((0..9).toSet(), plan.filter { it.group.id == v5 }.map { it.level }.toSet())
    }

    @Test fun currentCodecAndGroupFirst_thenSameCodecConfirmationFirst_andOneWarmRetry() {
        val first = group(v34, 8)
        val other = group(v34, 2)
        val differentCodec = group(v5, 2)
        val start = first.state(9)
        val device = ProbeDevice(start).apply {
            onWrite = { request, _ ->
                when (request) {
                    first.request(2) -> start
                    other.request(9) -> if (actual?.sampleRate == first.sampleRate) start else other.state(9)
                    other.request(0) -> other.state(0)
                    differentCodec.request(null) -> other.state(9)
                    else -> error("Unexpected request $request")
                }
            }
        }
        val scan = run(device, start, differentCodec.target(1), other.target(0), other.target(9),
            first.target(9), first.target(2))!!
        assertEquals(listOf(first.request(2), other.request(9), other.request(0), other.request(9),
            differentCodec.request(null)), device.writes)
        assertEquals(listOf(600L, 3000L, 0L, 0L, 3000L), device.elapsed)
        assertEquals(LhdcProbeStatus.CONFIRMED, scan.entries.single { it.target == other.target(9) }.status)
    }

    @Test fun missingPreReadUsesSetterPositionNotPreviousRequestForWindow() {
        val group = group(v34, 2)
        val start = group.state(9)
        val device = ProbeDevice(start).apply { readBefore = { null } }
        val scan = run(device, start, group.target(0))!!
        assertEquals(listOf(600L), device.elapsed)
        val entry = scan.entries.single()
        assertTrue(entry.covered)
        assertEquals(LhdcProbeStatus.NOT_ACHIEVED, entry.status)
    }

    @Test fun adjustmentConfirmsItsOwnGroupNotTheRequestedGroupAndIsNeverRewritten() {
        val first = group(v34, 2)
        val other = group(v34, 8)
        val start = first.state(null)
        val device = ProbeDevice(start).apply {
            onWrite = { _, _ -> other.state(0) }
        }
        val scan = run(device, start, first.target(0), other.target(0))!!
        assertEquals(listOf(first.request(0)), device.writes)
        assertEquals(listOf(LhdcProbeStatus.NOT_ACHIEVED, LhdcProbeStatus.CONFIRMED), scan.entries.map { it.status })
        assertTrue(scan.entries.all { it.covered })
    }

    @Test fun taglessBootstrapIsNotRepeatedButAnotherGroupCanAcquireTag() {
        val first = group(v5, 2)
        val other = group(v5, 8)
        val device = ProbeDevice(aac44State).apply {
            onWrite = { request, _ ->
                when (request) {
                    first.request(null) -> aac44State
                    other.request(null) -> other.state(0, 0x4000L)
                    other.request(1, 0x4000L) -> other.state(1, 0x4000L)
                    else -> error("Unexpected request $request")
                }
            }
        }
        val scan = run(device, aac44State, first.target(0), first.target(1), other.target(0), other.target(1))!!
        assertEquals(listOf(first.request(null), other.request(null), other.request(1, 0x4000L)), device.writes)
        assertEquals(listOf(false, false, true, true), scan.entries.map { it.covered })
        assertEquals(listOf(LhdcProbeStatus.UNCONFIRMED, LhdcProbeStatus.UNCONFIRMED,
            LhdcProbeStatus.CONFIRMED, LhdcProbeStatus.CONFIRMED), scan.entries.map { it.status })
        assertTrue(scan.canPublish(hasPrevious = false))
        assertFalse(scan.canPublish(hasPrevious = true))
    }

    @Test fun aWarmRetryIsBoundedAndDoesNotRequireLeavingAndReentering() {
        val group = group(v34, 2)
        val device = ProbeDevice(aac44State).apply {
            onWrite = { request, _ -> if (request == group.request(0) && writes.size == 1) aac44State else group.state(1) }
        }
        val scan = run(device, aac44State, group.target(0), group.target(1), group.target(7))!!
        assertEquals(listOf(group.request(0), group.request(1), group.request(0), group.request(7)), device.writes)
        assertEquals(listOf(3000L, 0L, 600L, 600L), device.elapsed)
        assertEquals(LhdcProbeStatus.NOT_ACHIEVED, scan.entries.first().status)
    }

    @Test fun bootstrapActualIsNotQualityDeadlineEvidence() {
        val group = group(v5, 2)
        val device = ProbeDevice(aac44State).apply {
            onWrite = { request, _ -> if (request.lhdcQuality == null) group.state(0, 0x4000L) else null }
        }
        val scan = run(device, aac44State, group.target(1), group.target(0))!!
        assertEquals(listOf(group.request(null), group.request(1, 0x4000L)), device.writes)
        assertEquals(listOf(LhdcProbeStatus.UNCONFIRMED, LhdcProbeStatus.CONFIRMED), scan.entries.map { it.status })
        assertTrue(scan.entries.all { it.covered })
    }

    @Test fun theFullQualityWriteAfterBootstrapIsAlreadyWarm() {
        val group = group(v5, 2)
        val device = ProbeDevice(aac44State).apply { onWrite = { _, _ -> group.state(0, 0x4000L) } }
        val scan = run(device, aac44State, group.target(1), group.target(0))!!

        assertEquals(listOf(group.request(null), group.request(1, 0x4000L)), device.writes)
        assertEquals(listOf(0L, 600L), device.elapsed)
        assertEquals(LhdcProbeStatus.NOT_ACHIEVED, scan.entries.first().status)
    }

    @Test fun setterBeforeConfirmsItsOwnTargetButDoesNotCountAsPostWriteEvidence() {
        val group = group(v34, 2)
        val device = ProbeDevice(aac44State).apply {
            readBefore = { null }
            setterBefore = { group.state(0) }
            onWrite = { _, _ -> null }
        }
        val scan = run(device, aac44State, group.target(1), group.target(0))!!

        assertEquals(listOf(group.request(1)), device.writes)
        assertEquals(listOf(LhdcProbeStatus.UNCONFIRMED, LhdcProbeStatus.CONFIRMED), scan.entries.map { it.status })
        assertEquals(2, scan.coveredCount)
        assertFalse(scan.hasPostWriteObservation)
        assertFalse(scan.canPublish(hasPrevious = false))
    }

    @Test fun aLaterSetterBeforeCountsAsPostWriteEvidenceWhenVerificationReadsAreSilent() {
        val group = group(v34, 2)
        val device = ProbeDevice(aac44State).apply {
            readBefore = { null }
            setterBefore = { group.state(if (writes.size == 1) 9 else 0) }
            onWrite = { _, _ -> null }
        }

        val scan = run(device, aac44State, group.target(0), group.target(1), group.target(9))!!

        assertEquals(listOf(group.request(0), group.request(1)), device.writes)
        assertEquals(listOf(LhdcProbeStatus.CONFIRMED, LhdcProbeStatus.UNCONFIRMED, LhdcProbeStatus.CONFIRMED),
            scan.entries.map { it.status })
        assertTrue(scan.hasPostWriteObservation)
        assertTrue(scan.canPublish(hasPrevious = true))
    }

    @Test fun failedTagContinuationAbortsInsteadOfPublishingTheCoveredFirstAttempt() {
        val group = group(v5, 2)
        val start = group.state(0)
        val device = ProbeDevice(start).apply {
            onWrite = { request, _ ->
                if (request.lhdcQuality?.tag == 0x4000L) throw SecurityException("setter denied")
                group.state(0, 0x4000L)
            }
        }

        assertThrows(IllegalStateException::class.java) { run(device, start, group.target(1)) }
        assertEquals(listOf(group.request(1), group.request(1, 0x4000L)), device.writes)
    }

    @Test fun confirmationBeforeAnyWriteCanComeFromMoreThanTheStartingSnapshot() {
        val group = group(v34, 2)
        val start = group.state(0)
        val device = ProbeDevice(start).apply { readBefore = { group.state(9) } }
        val scan = run(device, start, group.target(0), group.target(9))!!

        assertTrue(device.writes.isEmpty())
        assertFalse(scan.hasPostWriteObservation)
        assertTrue(scan.canPublish(hasPrevious = true))
    }

    @Test fun broadcastOnlyHitAndSilentTargetHaveFullCoverageButNotNegativeEvidence() {
        val group = group(v34, 2)
        val device = ProbeDevice(aac44State).apply {
            onWrite = { request, pending ->
                if (request == group.request(0)) pending.report(group.state(0))
                null
            }
        }
        val scan = run(device, aac44State, group.target(0), group.target(9))!!
        assertEquals(listOf(LhdcProbeStatus.CONFIRMED, LhdcProbeStatus.UNCONFIRMED), scan.entries.map { it.status })
        assertTrue(scan.entries.all { it.covered })
        assertTrue(scan.canPublish(hasPrevious = true))
    }

    @Test fun differingBroadcastAndUndecodableQualityDoNotProveAMiss() {
        val group = group(v34, 2)
        val start = group.state(null)
        val device = ProbeDevice(start).apply {
            onWrite = { request, pending ->
                if (request == group.request(0)) pending.report(group.state(1))
                if (request == group.request(0)) null else group.state(null)
            }
        }
        val scan = run(device, start, group.target(0), group.target(1), group.target(9))!!
        assertEquals(listOf(group.request(0), group.request(9)), device.writes)
        assertEquals(listOf(LhdcProbeStatus.UNCONFIRMED, LhdcProbeStatus.CONFIRMED, LhdcProbeStatus.UNCONFIRMED),
            scan.entries.map { it.status })
        assertTrue(scan.entries.all { it.covered })
    }

    @Test fun aTrustedReadAfterASilentWriteCanEstablishPostWriteObservation() {
        val group = group(v34, 2)
        val start = group.state(0)
        val device = ProbeDevice(start).apply {
            onWrite = { _, _ -> null }
            readBefore = { if (writes.isEmpty()) start else group.state(7) }
        }
        val scan = run(device, start, group.target(0), group.target(9), group.target(7))!!
        assertEquals(listOf(group.request(9)), device.writes)
        assertEquals(listOf(LhdcProbeStatus.CONFIRMED, LhdcProbeStatus.UNCONFIRMED, LhdcProbeStatus.CONFIRMED),
            scan.entries.map { it.status })
        assertTrue(scan.canPublish(hasPrevious = true))
    }

    @Test fun cancelDuringUnfinishedWriteDoesNotReturnAnExhaustedScan() {
        val group = group(v34, 2)
        val device = ProbeDevice(aac44State).apply { onWrite = { _, _ -> null } }
        var current = true
        device.clock.afterWait = { current = false }
        assertNull(run(device, aac44State, group.target(0), current = { current }))
        assertEquals(listOf(group.request(0)), device.writes)
    }

    @Test fun publicationRequiresNormalEvidenceAndProtectsPreviousCoverage() {
        val group = group(v34, 2)
        val confirmed = LhdcProbeEntry(group.target(0), LhdcProbeStatus.CONFIRMED, covered = true)
        val uncovered = LhdcProbeEntry(group.target(9), LhdcProbeStatus.UNCONFIRMED, covered = false)
        val covered = uncovered.copy(covered = true)
        val cases = listOf(
            Triple(LhdcProbeScan(emptyList(), false, false), false, false),
            Triple(LhdcProbeScan(listOf(confirmed), false, false), true, true),
            Triple(LhdcProbeScan(listOf(confirmed), false, true), false, false),
            Triple(LhdcProbeScan(listOf(covered), false, true), false, false),
            Triple(LhdcProbeScan(listOf(covered), true, true), true, true),
            Triple(LhdcProbeScan(listOf(confirmed, uncovered), false, false), false, false),
            Triple(LhdcProbeScan(listOf(confirmed, uncovered), true, true), true, false),
            Triple(LhdcProbeScan(listOf(uncovered), true, true), false, false),
        )
        for ((scan, withoutPrevious, withPrevious) in cases) {
            assertEquals(scan.toString(), withoutPrevious, scan.canPublish(hasPrevious = false))
            assertEquals(scan.toString(), withPrevious, scan.canPublish(hasPrevious = true))
        }
    }

    private fun run(device: ProbeDevice, start: CodecState, vararg targets: LhdcProbeTarget,
        current: () -> Boolean = { true }): LhdcProbeScan? =
        LhdcProbe(device.clock.engine).scan(device, start, targets.toSet(), current)

    private fun group(id: CodecId, rate: Int, bits: Int = 2) = LhdcProbeGroup(id, rate, bits, 2)
    private fun LhdcProbeGroup.target(level: Int) = LhdcProbeTarget(this, checkNotNull(LhdcCodec.fromId(id)), level)
    private fun LhdcProbeGroup.state(level: Int?, tag: Long = 0x8000L) =
        CodecState(id, sampleRate, bitsPerSample, channelMode, CodecSpecific(level?.let { tag or it.toLong() } ?: 0))
    private fun LhdcProbeGroup.request(level: Int?, tag: Long? = 0x8000L) =
        CodecRequest(id, sampleRate, bitsPerSample, channelMode,
            lhdcQuality = level?.let { LhdcQuality(checkNotNull(LhdcCodec.fromId(id)), it, tag) })

    private class ProbeDevice(var actual: CodecState?) : ApplyEngine.ReadableDevice {
        val clock = VerificationClock()
        val writes = mutableListOf<CodecRequest>()
        val elapsed = mutableListOf<Long>()
        var readBefore: () -> CodecState? = { actual }
        var setterBefore: () -> CodecState? = { actual }
        var onWrite: (CodecRequest, TestPendingWrite) -> CodecState? = { _, _ -> actual }

        override fun connected() = true
        override fun read() = readBefore()
        override fun write(request: CodecRequest, mode: ApplyEngine.Mode): ApplyEngine.PendingWrite {
            writes += request
            var after: CodecState? = null
            val pending = TestPendingWrite(request, setterBefore(), clock) { after }
            after = onWrite(request, pending).also { actual = it }
            return object : ApplyEngine.PendingWrite by pending {
                override fun close() {
                    elapsed += clock.millisSince(startedAtNanos)
                    pending.close()
                }
            }
        }
    }
}
