// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.function.LongSupplier

/** Verifies every write by bounded readback, including staged codec quality changes. */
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

    sealed interface WritePreparation {
        data class Confirmed(val actual: CodecState) : WritePreparation
    }

    interface LdacContinuation : AutoCloseable {
        fun prepare(deadline: CodecState): WritePreparation?
        override fun close()
    }

    interface PendingWrite : AutoCloseable, WritePreparation {
        val submitted: CodecRequest
        /** Usable current output immediately before invoking the setter, if available. */
        val before: CodecState?
        val startedAtNanos: Long
        /** Called before the deadline query, only when this dispatch can supply trusted LDAC evidence. */
        fun watchLdac(): LdacContinuation? = null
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

    internal fun applyForRestore(
        device: Device, target: CodecRequest, ready: CodecState?, current: () -> Boolean,
    ): Result {
        if (target.ldacPolicy == null || target.lhdcQuality != null || ready == null || !LdacQuality.isDefault(ready) ||
            ready.id?.key != target.id.key
        ) return apply(device, target, ready, current = current)

        val stages = mutableListOf<StageEvidence>()
        var continuation: LdacContinuation? = null
        try {
            val first = writeAndRead(device, false, current, stages, { device.write(target) },
                beforeDeadlineRead = { continuation = it.watchLdac() },
            ) { CodecRules.matches(target, it) }
            val result = continuation?.let { continueLdacRestore(device, target, first, it, current, stages) } ?: first
            return result.copy(stages = stages.toList())
        } finally {
            continuation?.close()
        }
    }

    private fun continueLdacRestore(
        device: Device, target: CodecRequest, first: Result, continuation: LdacContinuation,
        current: () -> Boolean, stages: MutableList<StageEvidence>,
    ): Result {
        if (first.status != Status.DIFFERENT) return first
        val stage = stages.single()
        val before = stage.before ?: return first
        val rateChanged = AudioParameters.isRate(before.sampleRate) && before.sampleRate != target.sampleRate
        val depthChanged = AudioParameters.isBitDepth(before.bitsPerSample) && target.unmetBitDepth(before.bitsPerSample) != null
        if (before.id?.key != target.id.key || !LdacQuality.isDefault(before) || (!rateChanged && !depthChanged)) return first

        val deadline = stage.deadlineDirect ?: return first
        if (!LdacQuality.isDefault(deadline) || !CodecRules.matches(target.copy(ldacPolicy = null), deadline) ||
            stage.observations.any { it.id?.key == target.id.key && !LdacQuality.isDefault(it) }
        ) return first

        val second = try {
            writeAndRead(device, false, current, stages, { continuation.prepare(deadline) }) {
                CodecRules.matches(target, it)
            }
        } catch (failure: InterruptedException) {
            throw failure
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            return first.copy(stageError = failure)
        } catch (failure: LinkageError) {
            return first.copy(stageError = failure)
        }
        return when {
            second.issue == Issue.NO_WRITE -> first
            second.status == Status.CANCELLED -> second
            second.actual == null -> second.copy(actual = deadline, stageOutput = deadline)
            else -> second
        }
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
        ): Result =
            writeAndRead(device, shortLhdcWindow, current, stages, { device.write(request) }, matches = matches)

        if (!current()) return Result.cancelled()
        val quality = target.lhdcQuality ?: return attempt(target)
        if (quality.codec == LhdcCodec.V34) return attempt(
            target.copy(lhdcQuality = quality.copy(tag = LhdcCodec.STANDARD_TAG)),
        )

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
        shortLhdcWindow: Boolean,
        current: () -> Boolean,
        stages: MutableList<StageEvidence>,
        write: () -> WritePreparation?,
        beforeDeadlineRead: ((PendingWrite) -> Unit)? = null,
        matches: (CodecState) -> Boolean,
    ): Result {
        if (!current() || !device.connected() || !current()) return Result.cancelled()
        val pending = when (val prepared = write()) {
            is PendingWrite -> prepared
            is WritePreparation.Confirmed -> return if (current())
                Result(Status.VERIFIED, prepared.actual, "Target confirmed before the LDAC follow-up")
            else Result.cancelled()
            null -> return if (current() && device.connected())
                Result(Status.UNVERIFIED, null, "No codec write was sent", issue = Issue.NO_WRITE)
            else Result.cancelled()
        }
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
                        if (atDeadline) beforeDeadlineRead?.invoke(pending)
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
                            atDeadline && (broadcast == null || if (LdacQuality.supports(it.id)) {
                                it.sameLdacOutput(broadcast.actual)
                            } else it.sameOutput(broadcast.actual))
                        }
                        stages += StageEvidence(pending.submitted, observations, deadlineDirect, before)
                        val result = when {
                            matched -> Result(Status.VERIFIED, actual, "Applied and verified")
                            actual == null -> Result(Status.UNVERIFIED, null, error)
                            else -> Result(Status.DIFFERENT, actual, "Negotiated output differs from target")
                        }
                        outcome = result.status
                        return result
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
        return Result.cancelled()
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
