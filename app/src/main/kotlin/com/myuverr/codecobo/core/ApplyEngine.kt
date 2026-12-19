// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.function.LongSupplier

/** Verifies every write by bounded readback, including LHDC V5's tag negotiation. */
class ApplyEngine(private val clock: LongSupplier = LongSupplier(System::nanoTime)) {
    enum class Status { VERIFIED, DIFFERENT, UNVERIFIED, CANCELLED }

    /** A cancelled setter window does not count as probe coverage. */
    data class StageEvidence(
        val submitted: CodecRequest,
        /** States seen after dispatch, not acknowledgements that the setter produced them. */
        val observations: Set<CodecState>,
        /** Only a usable direct query made at the deadline with no conflicting latest report. */
        val deadlineDirect: CodecState?,
        val before: CodecState?,
    )

    data class Result(
        val status: Status,
        val actual: CodecState?,
        val detail: String,
        val stages: List<StageEvidence> = emptyList(),
        internal val continuationFailed: Boolean = false,
    ) {
        companion object {
            internal fun cancelled() = Result(Status.CANCELLED, null, "Device or operation is no longer current")
        }
    }

    interface Device {
        @Throws(Exception::class)
        fun connected(): Boolean
        /** Arms a new observation window before invoking the setter; null means no write was sent. */
        @Throws(Exception::class)
        fun write(request: CodecRequest): PendingWrite?
        fun sessionLhdcTag(id: CodecId): Long? = null
    }

    interface ReadableDevice : Device {
        @Throws(Exception::class)
        fun read(): CodecState?
    }

    data class Report(val actual: CodecState, val receivedAtNanos: Long)

    interface PendingWrite : AutoCloseable {
        val submitted: CodecRequest
        /** Usable current output immediately before invoking the setter, if available. */
        val before: CodecState?
        val startedAtNanos: Long
        fun isCurrent(): Boolean
        @Throws(Exception::class)
        fun readDirect(): CodecState?
        /** Drains reports received after the write boundary for this device and generation, in reception order. */
        fun drainReports(): List<Report>
        /** Learns a session tag hint only from a report adopted in place of a direct read. */
        fun rememberBroadcastTag(actual: CodecState) = Unit
        /** Also returns immediately if a report arrived before the wait. */
        @Throws(InterruptedException::class)
        fun awaitReport(timeoutNanos: Long): Boolean
        override fun close()
    }

    /** A short LHDC window requires a matching audio configuration immediately before dispatch. */
    fun apply(
        device: Device,
        target: CodecRequest,
        before: CodecState?,
        saved: CodecRequest? = null,
        shortLhdcWindow: Boolean = false,
        current: () -> Boolean,
    ): Result {
        val stages = mutableListOf<StageEvidence>()
        return applyStages(device, target, before, saved, shortLhdcWindow, current, stages).copy(stages = stages.toList())
    }

    private fun applyStages(
        device: Device,
        target: CodecRequest,
        before: CodecState?,
        saved: CodecRequest?,
        shortLhdcWindow: Boolean,
        current: () -> Boolean,
        stages: MutableList<StageEvidence>,
    ): Result {
        fun attempt(
            request: CodecRequest,
            matches: (CodecState) -> Boolean = { CodecRules.matches(request, it) },
        ): Attempt =
            writeAndRead(device, request, shortLhdcWindow, current, stages, matches)

        if (!current()) return Result.cancelled()
        val quality = target.lhdcQuality ?: return attempt(target).result
        if (quality.codec == LhdcCodec.V34) return attempt(
            target.copy(lhdcQuality = quality.copy(tag = LhdcCodec.STANDARD_TAG)),
        ).result

        val activeTag = target.observedLhdcTag(before)
        val prepared = target.withLhdcTag(before, device.sessionLhdcTag(target.id), saved)
        val firstTag = prepared.lhdcQuality?.tag
        if (firstTag != null) {
            val (first, sentTag) = attempt(prepared)
            if (first.status == Status.CANCELLED || first.status == Status.VERIFIED) return first

            val observed = first.actual
            val newTag = target.observedLhdcTag(observed)
            if (newTag != null && newTag != sentTag) {
                return finishQuality(current, observed) { attempt(target.withLhdcTag(observed)).result }
            }

            // A rejected hint can fall back to the ordinary switch only while another codec is active.
            if (activeTag != null || sentTag != firstTag || !target.isSwitchFrom(observed ?: before)) return first
        } else if (!target.isSwitchFrom(before)) {
            return missingTag(before)
        }

        val ordinary = target.copy(lhdcQuality = null)
        val switched = attempt(ordinary) {
            CodecRules.matches(ordinary, it) && target.observedLhdcTag(it) != null
        }.result
        val actual = switched.actual
        if (switched.status != Status.VERIFIED) {
            return if (CodecRules.matches(ordinary, actual)) missingTag(actual) else switched
        }
        if (CodecRules.matches(target, actual)) return switched
        return finishQuality(current, actual) { attempt(target.withLhdcTag(actual)).result }
    }

    private fun CodecRequest.isSwitchFrom(actual: CodecState?): Boolean =
        actual?.id?.key?.let { it != id.key } == true

    private fun missingTag(actual: CodecState?) =
        Result(Status.UNVERIFIED, actual, "LHDC quality tag is unavailable or invalid")

    private fun finishQuality(current: () -> Boolean, observed: CodecState?, apply: () -> Result): Result {
        val result = try {
            apply()
        } catch (failure: InterruptedException) {
            throw failure
        } catch (failure: Exception) {
            Result(Status.UNVERIFIED, null, failure.toString(), continuationFailed = true)
        } catch (failure: LinkageError) {
            Result(Status.UNVERIFIED, null, failure.toString(), continuationFailed = true)
        }
        if (!current() || result.status == Status.CANCELLED) return Result.cancelled()
        return result.copy(actual = result.actual ?: observed)
    }

    private data class Attempt(val result: Result, val sentTag: Long? = null)

    private fun writeAndRead(
        device: Device,
        target: CodecRequest,
        shortLhdcWindow: Boolean,
        current: () -> Boolean,
        stages: MutableList<StageEvidence>,
        matches: (CodecState) -> Boolean,
    ): Attempt {
        if (!current() || !device.connected() || !current()) return Attempt(Result.cancelled())
        val pending = device.write(target) ?: return Attempt(
            if (current() && device.connected()) missingTag(null) else Result.cancelled(),
        )
        val before = pending.before
        val observations = linkedSetOf<CodecState>()
        try {
            pending.use {
                val short = shortLhdcWindow && pending.submitted.isSameLhdcGroup(before)
                val window = MILLISECONDS.toNanos(if (short) WARM_LHDC_WINDOW_MS else VERIFY_WINDOW_MS)
                val step = window / 3
                val start = pending.startedAtNanos
                val end = start + window
                var nextRead = start
                var actual: CodecState? = null
                var lastDirectAt = start
                var lastBroadcast: Report? = null
                var error = "No verifiable state returned"
                fun valid() = current() && pending.isCurrent()
                while (valid()) {
                    val wait = nextRead - clock.asLong
                    if (wait > 0 && !pending.awaitReport(minOf(wait, MILLISECONDS.toNanos(CURRENT_CHECK_MS)))) continue
                    if (!valid() || !device.connected() || !valid()) break
                    val atDeadline = clock.asLong - end >= 0
                    val direct = try {
                        pending.readDirect()
                    } catch (failure: InterruptedException) {
                        throw failure
                    } catch (failure: Exception) {
                        error = failure.toString()
                        null
                    }
                    val readAt = clock.asLong
                    val reports = pending.drainReports()
                    if (!valid()) break
                    for (report in reports) {
                        if (report.receivedAtNanos - end > 0) continue
                        lastBroadcast = report
                        observations += report.actual
                        if (direct == null && report.receivedAtNanos > lastDirectAt) {
                            actual = report.actual
                            pending.rememberBroadcastTag(report.actual)
                        }
                    }
                    if (direct != null) {
                        actual = direct
                        observations += direct
                        lastDirectAt = readAt
                    }
                    val matched = actual?.let(matches) == true
                    if (matched || atDeadline) {
                        val broadcast = lastBroadcast
                        val deadlineDirect = direct?.takeIf {
                            atDeadline && (broadcast == null || it.sameOutput(broadcast.actual))
                        }
                        stages += StageEvidence(pending.submitted, observations, deadlineDirect, before)
                        val result = when {
                            matched -> Result(Status.VERIFIED, actual, "Applied and verified")
                            actual == null -> Result(Status.UNVERIFIED, null, error)
                            else -> Result(Status.DIFFERENT, actual, "Negotiated output differs from target")
                        }
                        return Attempt(result, pending.submitted.lhdcQuality?.tag)
                    }
                    // Event-triggered reads do not postpone the sparse fallback schedule.
                    if (readAt >= nextRead) nextRead = minOf(end, start + ((readAt - start) / step + 1) * step)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return Attempt(Result.cancelled())
    }

    private fun CodecRequest.isSameLhdcGroup(before: CodecState?): Boolean =
        lhdcQuality != null && bitsPerSample != 0 && channelMode != 0 && before != null &&
            CodecRules.matches(copy(lhdcQuality = null), before)

    private companion object {
        const val WARM_LHDC_WINDOW_MS = 600L
        const val VERIFY_WINDOW_MS = 3_000L
        const val CURRENT_CHECK_MS = 100L
    }
}
