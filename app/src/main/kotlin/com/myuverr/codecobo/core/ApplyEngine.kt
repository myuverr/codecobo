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

    enum class Issue { LHDC_TAG_UNAVAILABLE, CONTINUATION_EXCEPTION, NO_WRITE }

    data class Result(
        val status: Status,
        val actual: CodecState?,
        val detail: String,
        val stages: List<StageEvidence> = emptyList(),
        val issue: Issue? = null,
        val stageError: Throwable? = null,
        val stageOutput: CodecState? = actual,
    ) {
        internal val continuationFailed get() = issue == Issue.CONTINUATION_EXCEPTION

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

    enum class ObservationSource { DIRECT_READ, CODEC_REPORT }
    enum class DirectRead { OUTPUT, NO_OUTPUT, FAILED }

    data class Verification(
        val status: Status?, val actual: CodecState?, val source: ObservationSource?,
        val reads: Int, val usableReads: Int, val reports: Int, val distinct: Int, val outputObservations: Int,
        val durationNanos: Long, val lastReadFailure: Throwable?,
        val outputOffsetNanos: Long?, val lastDirectRead: DirectRead?,
    )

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
        fun outputObserved(actual: CodecState, source: ObservationSource, index: Int) = Unit
        fun verificationFinished(evidence: Verification) = Unit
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
        Result(Status.UNVERIFIED, actual, "LHDC quality tag is unavailable or invalid", issue = Issue.LHDC_TAG_UNAVAILABLE)

    private fun finishQuality(current: () -> Boolean, observed: CodecState?, apply: () -> Result): Result {
        val result = try {
            apply()
        } catch (failure: InterruptedException) {
            throw failure
        } catch (failure: Exception) {
            continuationException(failure)
        } catch (failure: LinkageError) {
            continuationException(failure)
        }
        if (!current() || result.status == Status.CANCELLED) return Result.cancelled()
        val detail = if (result.issue == Issue.NO_WRITE) "The follow-up LHDC quality write was not sent" else result.detail
        return result.copy(actual = result.actual ?: observed, detail = detail)
    }

    private fun continuationException(error: Throwable) =
        Result(Status.UNVERIFIED, null, error.toString(), issue = Issue.CONTINUATION_EXCEPTION, stageError = error)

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
            if (current() && device.connected())
                Result(Status.UNVERIFIED, null, "No codec write was sent", issue = Issue.NO_WRITE)
            else Result.cancelled(),
        )
        val before = pending.before
        val observations = linkedSetOf<CodecState>()
        var outcome: Status? = null
        var actual: CodecState? = null
        var source: ObservationSource? = null
        var reads = 0
        var usableReads = 0
        var acceptedReports = 0
        var previousOutput: CodecState? = null
        var outputObservations = 0
        var lastReadFailure: Throwable? = null
        var lastDirectRead: DirectRead? = null
        var outputAt: Long? = null
        try {
            pending.use {
                val short = shortLhdcWindow && pending.submitted.isSameLhdcGroup(before)
                val window = MILLISECONDS.toNanos(if (short) WARM_LHDC_WINDOW_MS else VERIFY_WINDOW_MS)
                val step = window / 3
                val start = pending.startedAtNanos
                val end = start + window
                var nextRead = start
                var lastDirectAt = start
                var lastBroadcast: Report? = null
                var error = "No verifiable state returned"
                fun valid() = current() && pending.isCurrent()
                while (valid()) {
                    val wait = nextRead - clock.asLong
                    if (wait > 0 && !pending.awaitReport(minOf(wait, MILLISECONDS.toNanos(CURRENT_CHECK_MS)))) continue
                    if (!valid() || !device.connected() || !valid()) break
                    val atDeadline = clock.asLong - end >= 0
                    reads++
                    val direct = try {
                        pending.readDirect().also { lastDirectRead = if (it == null) DirectRead.NO_OUTPUT else DirectRead.OUTPUT }
                    } catch (failure: InterruptedException) {
                        throw failure
                    } catch (failure: Exception) {
                        lastReadFailure = failure
                        lastDirectRead = DirectRead.FAILED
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
                        acceptedReports++
                        if (direct == null && report.receivedAtNanos > lastDirectAt) {
                            actual = report.actual
                            source = ObservationSource.CODEC_REPORT
                            outputAt = report.receivedAtNanos
                            pending.rememberBroadcastTag(report.actual)
                        }
                    }
                    if (direct != null) {
                        actual = direct
                        source = ObservationSource.DIRECT_READ
                        outputAt = readAt
                        usableReads++
                        observations += direct
                        lastDirectAt = readAt
                    }
                    if (actual != null && source != null && previousOutput?.sameOutput(actual) != true) {
                        previousOutput = actual
                        outputObservations++
                        // Retain the first changes during verification, plus the aggregate and final output.
                        if (outputObservations <= 3) pending.outputObserved(actual, source, outputObservations)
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
                        outcome = result.status
                        return Attempt(result, pending.submitted.lhdcQuality?.tag)
                    }
                    // Event-triggered reads do not postpone the sparse fallback schedule.
                    if (readAt >= nextRead) nextRead = minOf(end, start + ((readAt - start) / step + 1) * step)
                }
            }
            outcome = Status.CANCELLED
        } catch (_: InterruptedException) {
            outcome = Status.CANCELLED
            Thread.currentThread().interrupt()
        } finally {
            pending.verificationFinished(Verification(outcome, actual, source, reads, usableReads, acceptedReports,
                observations.size, outputObservations, clock.asLong - pending.startedAtNanos, lastReadFailure,
                outputAt?.minus(pending.startedAtNanos), lastDirectRead))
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
