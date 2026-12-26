// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.function.LongSupplier

/** Verifies every write by bounded readback, including staged codec quality changes. */
class ApplyEngine(private val clock: LongSupplier = LongSupplier(System::nanoTime)) {
    enum class Status { VERIFIED, DIFFERENT, UNVERIFIED, CANCELLED }
    enum class Mode { APPLICATION, PROTOCOL, PROBE }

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
        fun write(request: CodecRequest, mode: Mode): WritePreparation?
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

    sealed interface WritePreparation {
        data class Confirmed(val actual: CodecState) : WritePreparation
        data object Unsupported : WritePreparation
    }

    interface PendingWrite : AutoCloseable, WritePreparation {
        val submitted: CodecRequest
        /** Usable current output immediately before invoking the setter, if available. */
        val before: CodecState?
        val startedAtNanos: Long
        /** The writer must revalidate this observation, eligibility and the cutoff before dispatch. */
        fun correct(actual: CodecState, at: Long, late: Boolean, cutoff: Long): WritePreparation? = null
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

    fun apply(
        device: Device,
        target: CodecRequest,
        before: CodecState?,
        saved: CodecRequest? = null,
        mode: Mode = Mode.APPLICATION,
        current: () -> Boolean,
    ): Result {
        val stages = mutableListOf<StageEvidence>()
        return applyStages(device, target, before, saved, mode, current, stages).copy(stages = stages.toList())
    }

    private fun applyStages(
        device: Device,
        target: CodecRequest,
        before: CodecState?,
        saved: CodecRequest?,
        mode: Mode,
        current: () -> Boolean,
        stages: MutableList<StageEvidence>,
    ): Result {
        if (!current()) return Result.cancelled()
        val quality = target.lhdcQuality
        if (quality?.codec?.negotiatesTag != true) {
            val request = if (quality != null) target.copy(lhdcQuality = quality.copy(tag = LhdcCodec.STANDARD_TAG)) else target
            return writeAndRead(device, request, mode, current, stages) { CodecRules.matches(target, it) }
        }

        val protocol = if (mode == Mode.PROBE) Mode.PROBE else Mode.PROTOCOL
        fun attempt(request: CodecRequest, matches: (CodecState) -> Boolean = { CodecRules.matches(request, it) }) =
            writeAndRead(device, request, protocol, current, stages, matches)

        val activeTag = target.observedLhdcTag(before)
        val prepared = target.withLhdcTag(before, device.sessionLhdcTag(target.id), saved)
        val firstTag = prepared.lhdcQuality?.tag
        if (firstTag != null) {
            val first = attempt(prepared)
            if (first.status == Status.CANCELLED || first.status == Status.VERIFIED) return first

            val sentTag = stages.singleOrNull()?.submitted?.lhdcQuality?.tag
            val observed = first.actual
            val newTag = target.observedLhdcTag(observed)
            if (newTag != null && newTag != sentTag) {
                return finishQuality(current, observed) { attempt(target.withLhdcTag(observed)) }
            }

            // A rejected hint can fall back to the ordinary switch only while another codec is active.
            if (activeTag != null || sentTag != firstTag || !target.isSwitchFrom(observed ?: before)) return first
        } else if (!target.isSwitchFrom(before)) {
            return missingTag(before)
        }

        val ordinary = target.copy(lhdcQuality = null)
        val switched = attempt(ordinary) {
            CodecRules.matches(ordinary, it) && target.observedLhdcTag(it) != null
        }
        val actual = switched.actual
        if (switched.status != Status.VERIFIED) {
            return if (CodecRules.matches(ordinary, actual)) missingTag(actual) else switched
        }
        if (CodecRules.matches(target, actual)) return switched
        return finishQuality(current, actual) { attempt(target.withLhdcTag(actual)) }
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

    private fun writeAndRead(
        device: Device,
        request: CodecRequest,
        mode: Mode,
        current: () -> Boolean,
        stages: MutableList<StageEvidence>,
        matches: (CodecState) -> Boolean,
    ): Result {
        if (!current() || !device.connected() || !current()) return Result.cancelled()
        var pending = when (val prepared = device.write(request, mode)) {
            is PendingWrite -> prepared
            is WritePreparation.Confirmed -> return if (current())
                Result(Status.VERIFIED, prepared.actual, "Actual output verified")
            else Result.cancelled()
            WritePreparation.Unsupported, null -> return if (current() && device.connected())
                Result(Status.UNVERIFIED, null, "No codec write was sent", issue = Issue.NO_WRITE)
            else Result.cancelled()
        }
        val schedule = if (mode == Mode.APPLICATION) OrdinaryWindow(pending.startedAtNanos) else null
        var previous: CodecState? = null
        while (true) when (val stage = verify(pending, device, mode, current, stages, matches, schedule)) {
            is Readback.Next -> {
                previous = stage.actual
                pending = stage.pending
            }
            is Readback.Finished -> return stage.result.let {
                if (it.status == Status.CANCELLED || it.actual != null) it
                else it.copy(actual = previous, stageOutput = previous)
            }
        }
    }

    private sealed interface Readback {
        data class Finished(val result: Result) : Readback
        data class Next(val pending: PendingWrite, val actual: CodecState) : Readback
    }

    private class OrdinaryWindow(val start: Long) {
        val end = start + MILLISECONDS.toNanos(4_000)
        private var slot = 0

        data class Opportunity(val late: Boolean, val cutoff: Long)

        fun opportunity(startedRead: Long, now: Long): Opportunity? {
            while (slot < 2) {
                val late = slot == 1
                val opens = start + MILLISECONDS.toNanos(if (late) 3_000 else 1_000)
                if (startedRead - opens < 0) return null
                slot++
                val cutoff = opens + MILLISECONDS.toNanos(500)
                if (now - cutoff < 0) return Opportunity(late, cutoff)
            }
            return null
        }
    }

    private fun verify(
        pending: PendingWrite, device: Device, mode: Mode, current: () -> Boolean,
        stages: MutableList<StageEvidence>, matches: (CodecState) -> Boolean, ordinary: OrdinaryWindow?,
    ): Readback {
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
        fun finish(result: Result, deadlineDirect: CodecState? = null): Readback.Finished {
            stages += StageEvidence(pending.submitted, observations, deadlineDirect, before)
            outcome = result.status
            return Readback.Finished(result)
        }
        try {
            pending.use {
                val short = mode == Mode.PROBE && pending.submitted.isSameLhdcGroup(before)
                val window = MILLISECONDS.toNanos(if (short) WARM_LHDC_WINDOW_MS else VERIFY_WINDOW_MS)
                val step = if (ordinary == null) window / 3 else MILLISECONDS.toNanos(1_000)
                val start = ordinary?.start ?: pending.startedAtNanos
                val end = ordinary?.end ?: start + window
                var nextRead = minOf(end, pending.startedAtNanos)
                var lastDirectAt = pending.startedAtNanos
                var lastBroadcast: Report? = null
                var error = "No verifiable state returned"
                fun valid() = current() && pending.isCurrent()
                while (valid()) {
                    val wait = nextRead - clock.asLong
                    if (wait > 0 && !pending.awaitReport(minOf(wait, MILLISECONDS.toNanos(CURRENT_CHECK_MS)))) continue
                    if (!valid() || !device.connected() || !valid()) break
                    val startedRead = clock.asLong
                    val atDeadline = startedRead - end >= 0
                    val readDue = ordinary == null || startedRead - nextRead >= 0
                    val direct = if (!readDue) null else try {
                        reads++
                        pending.readDirect().also { lastDirectRead = if (it == null) DirectRead.NO_OUTPUT else DirectRead.OUTPUT }
                    } catch (failure: InterruptedException) {
                        throw failure
                    } catch (failure: CancellationException) {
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
                    var lateConflict = false
                    for (report in reports) {
                        val late = report.receivedAtNanos - end > 0
                        if (late && (ordinary == null || matches(report.actual))) continue
                        if (lastBroadcast?.let { report.receivedAtNanos < it.receivedAtNanos } != true) lastBroadcast = report
                        observations += report.actual
                        acceptedReports++
                        if (late && direct != null && report.receivedAtNanos >= startedRead && matches(direct)) {
                            lateConflict = true
                        }
                        val newer = report.receivedAtNanos > (outputAt ?: lastDirectAt)
                        if ((direct == null || lateConflict) && newer) {
                            actual = report.actual
                            source = ObservationSource.CODEC_REPORT
                            outputAt = report.receivedAtNanos
                            if (!late) pending.rememberBroadcastTag(report.actual)
                        }
                    }
                    if (direct != null && !lateConflict) {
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
                    if ((matched && !lateConflict) || atDeadline || ordinary != null && readAt - end >= 0) {
                        val broadcast = lastBroadcast
                        val deadlineDirect = direct?.takeIf {
                            atDeadline && (broadcast == null || if (LdacQuality.supports(it.id)) {
                                it.sameLdacOutput(broadcast.actual)
                            } else it.sameOutput(broadcast.actual))
                        }
                        return finish(when {
                            matched && !lateConflict -> Result(Status.VERIFIED, actual, "Applied and verified")
                            actual == null -> Result(Status.UNVERIFIED, null, error)
                            else -> Result(Status.DIFFERENT, actual, "Negotiated output differs from target")
                        }, deadlineDirect)
                    }
                    val chance = if (readDue) ordinary?.opportunity(startedRead, readAt) else null
                    if (chance != null && direct != null) {
                        val different = Result(Status.DIFFERENT, direct, "Negotiated output differs from target")
                        val correction = try {
                            pending.correct(direct, readAt, chance.late, chance.cutoff)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            finish(different)
                            return Readback.Finished(Result.cancelled())
                        } catch (_: CancellationException) {
                            finish(different)
                            return Readback.Finished(Result.cancelled())
                        } catch (failure: Exception) {
                            return finish(different.copy(stageError = failure))
                        } catch (failure: LinkageError) {
                            return finish(different.copy(stageError = failure))
                        }
                        when (correction) {
                            is PendingWrite -> {
                                finish(different)
                                return Readback.Next(correction, direct)
                            }
                            is WritePreparation.Confirmed -> {
                                finish(different)
                                return Readback.Finished(if (current()) Result(Status.VERIFIED, correction.actual, "Actual output verified")
                                    else Result.cancelled())
                            }
                            WritePreparation.Unsupported -> return finish(different)
                            null -> if (!valid()) {
                                finish(different)
                                return Readback.Finished(Result.cancelled())
                            }
                        }
                    }
                    // Event-triggered observations do not postpone the sparse fallback schedule.
                    if (readDue) nextRead = minOf(end, start + ((readAt - start) / step + 1) * step)
                }
            }
            outcome = Status.CANCELLED
        } catch (_: InterruptedException) {
            outcome = Status.CANCELLED
            Thread.currentThread().interrupt()
        } catch (_: CancellationException) {
            outcome = Status.CANCELLED
        } catch (failure: Exception) {
            if (ordinary == null) throw failure
            return finish(Result(Status.UNVERIFIED, actual, failure.toString(), stageError = failure))
        } catch (failure: LinkageError) {
            if (ordinary == null) throw failure
            return finish(Result(Status.UNVERIFIED, actual, failure.toString(), stageError = failure))
        } finally {
            pending.verificationFinished(Verification(outcome, actual, source, reads, usableReads, acceptedReports,
                observations.size, outputObservations, clock.asLong - pending.startedAtNanos, lastReadFailure,
                outputAt?.minus(pending.startedAtNanos), lastDirectRead))
        }
        return Readback.Finished(Result.cancelled())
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
