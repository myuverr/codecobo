// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplyEngineTest {
    private val v5 = CodecId.Extended(0x4C35053AFF)
    private val v34 = CodecId.Extended(0x33053AFF)
    private val target = CodecRequest(v5, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6))

    private fun observed(word: Long, id: CodecId = v5) = CodecState(id, 2, 1, 2, CodecSpecific(one = word))

    @Test
    fun activeTargetWithoutATagDoesNotRewriteEvenIfAudioParametersDiffer() {
        val device = Simulated(observed(0).copy(sampleRate = 8)) { error("No write expected") }

        assertEquals(ApplyEngine.Status.UNVERIFIED, apply(device).status)
        assertTrue(device.tags.isEmpty())
    }

    @Test
    fun oneOrdinarySwitchWithNoTagLeavesThePartialOutputUnverified() {
        val actual = observed(0)
        val device = Simulated(aac48State) { actual }

        val result = apply(device)
        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(actual, result.actual)
        assertEquals(listOf<Long?>(null), device.tags)
    }

    @Test
    fun sessionTagWinsOverTheSavedHintWhenTheActiveCodecDoesNotReportATag() {
        val device = Simulated(observed(0), sessionTag = 0x4000) { observed(0x4006) }
        val saved = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 5, 0x8000))

        assertEquals(ApplyEngine.Status.VERIFIED, apply(device, saved = saved).status)
        assertEquals(listOf(0x4000L), device.tags)
    }

    @Test
    fun aSavedHintForAnotherCodecIsNotUsed() {
        val device = Simulated(observed(0)) { error("No write expected") }
        val saved = target.copy(id = CodecId.Legacy(19), lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))

        assertEquals(ApplyEngine.Status.UNVERIFIED, apply(device, saved = saved).status)
        assertTrue(device.tags.isEmpty())
    }

    @Test
    fun learnsTagAfterSwitchAndRetainsPartialOutputWhenQualityIsRejected() {
        val actual = observed(0x4009)
        val device = Simulated(aac48State) { actual }
        val result = apply(device)
        assertEquals(listOf(null, 0x4000L), device.tags)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(actual, result.actual)
    }

    @Test
    fun recoversFromHistoricalTagWithoutProbing() {
        val device = Simulated(aac48State) { write ->
            when (write.lhdcQuality?.tag) {
                0x8000L -> aac48State
                0x4000L -> observed(0x4006)
                else -> observed(0x4009)
            }
        }
        val result = apply(device, saved = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 5, 0x8000)))
        assertEquals(listOf(0x8000L, null, 0x4000L), device.tags)
        assertEquals(ApplyEngine.Status.VERIFIED, result.status)
    }

    @Test
    fun adaptsToDifferentReadbackTagButNeverRewritesWithTheSameTag() {
        val device = Simulated(aac48State) { observed(0x4009) }
        val result = apply(device, target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000)))
        assertEquals(listOf(0x8000L, 0x4000L), device.tags)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
    }

    @Test
    fun currentTagWinsOverSessionAndSavedHints() {
        val active = Simulated(observed(0x4009), sessionTag = 0x8000) { observed(0x4006) }
        assertEquals(ApplyEngine.Status.VERIFIED,
            apply(active, saved = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))).status)
        assertEquals(listOf(0x4000L), active.tags)
    }

    @Test
    fun cancellationStopsBetweenWrites() {
        var current = true
        val cancelled = Simulated(aac48State) { current = false; observed(0x4009) }
        assertEquals(ApplyEngine.Status.CANCELLED, apply(cancelled, current = { current }).status)
        assertEquals(listOf<Long?>(null), cancelled.tags)
    }

    @Test
    fun adaptiveSwitchNeedsNoSecondWriteWhenAlreadyAchieved() {
        val device = Simulated(aac48State) { observed(0x8009) }
        val adaptive = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 9))
        assertEquals(ApplyEngine.Status.VERIFIED, apply(device, adaptive).status)
        assertEquals(listOf<Long?>(null), device.tags)

        val v3 = Simulated(aac48State) { observed(0x8000, v34) }
        val zero = target.copy(id = v34, lhdcQuality = LhdcQuality(LhdcCodec.V34, 0))
        assertEquals(ApplyEngine.Status.VERIFIED, apply(v3, zero).status)
        assertEquals(listOf(0x8000L), v3.tags)
    }

    @Test
    fun theTagJustBeforeWritingTakesPrecedenceWithoutTriggeringAnExtraWrite() {
        val latest = observed(0x4009)
        val device = Simulated(aac48State, prepare = { it.withLhdcTag(latest) }) { latest }
        val historical = target.copy(lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))
        val result = apply(device, historical)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(listOf(0x4000L), device.tags)
    }

    @Test
    fun rejectsAnUnappliedLevelWithoutTryingAnotherTag() {
        val output = observed(0x8005)
        val device = Simulated(output) { output }
        val result = apply(device)
        assertEquals(ApplyEngine.Status.DIFFERENT, result.status)
        assertEquals(output, result.actual)
        assertEquals(listOf(0x8000L), device.tags)
    }

    @Test
    fun missingQualityReadbackDoesNotHideTheEarlierSuccessfulSwitch() {
        val switched = observed(0x8009)
        val device = Simulated(aac48State) { request -> if (request.lhdcQuality == null) switched else null }
        val result = apply(device)
        assertEquals(listOf(null, 0x8000L), device.tags)
        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(switched, result.actual)
    }

    @Test
    fun aTagTheStackCannotEncodeFailsWithoutAnOrdinarySwitchFallback() {
        val device = Simulated(observed(0), sessionTag = 0x4000, submit = { null }) {
            error("A failed tag write must not fall back to the ordinary switch")
        }

        val result = apply(device)

        assertEquals(ApplyEngine.Status.UNVERIFIED, result.status)
        assertEquals(1, device.requests.size)
        assertTrue(device.tags.isEmpty())
    }

    private fun apply(
        device: Simulated,
        request: CodecRequest = target,
        saved: CodecRequest? = null,
        current: () -> Boolean = { true },
    ) = ApplyEngine { }.apply(device, request, device.read(), saved, current)

    private class Simulated(
        initial: CodecState,
        val prepare: (CodecRequest) -> CodecRequest = { it },
        val sessionTag: Long? = null,
        val submit: (CodecRequest) -> CodecRequest? = { it },
        val negotiate: (CodecRequest) -> CodecState?,
    ) : ApplyEngine.Device {
        private var actual: CodecState? = initial
        val tags = mutableListOf<Long?>()
        val requests = mutableListOf<CodecRequest>()
        override fun read() = actual
        override fun readBack() = read()
        override fun connected() = true
        override fun sessionLhdcTag(id: CodecId) = sessionTag
        override fun write(request: CodecRequest): CodecRequest? {
            requests += request
            val submitted = submit(prepare(request)) ?: return null
            tags += submitted.lhdcQuality?.tag
            actual = negotiate(submitted)
            return submitted
        }
    }
}
