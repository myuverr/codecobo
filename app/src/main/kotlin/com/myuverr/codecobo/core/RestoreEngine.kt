// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.concurrent.CancellationException
import java.util.function.BooleanSupplier

/** Waits for readiness, then applies and verifies the saved request. */
class RestoreEngine(private val pause: Pause, private val engine: ApplyEngine) {
    fun interface Pause {
        @Throws(InterruptedException::class)
        fun await()
    }
    enum class Status { MATCHED, VERIFIED, DIFFERENT, UNVERIFIED, CANCELLED, FAILED }
    enum class Reason { ASSOCIATION_MISSING, READINESS_TIMEOUT, TARGET_UNSUPPORTED, ALREADY_MATCHED, VERIFICATION, LHDC_TAG_UNAVAILABLE, CONTINUATION_EXCEPTION, NO_WRITE, INVALIDATED, EXCEPTION }
    data class Ready(val actual: CodecState?, val capabilities: List<CodecCapability>, val direct: Boolean = false)
    data class Readiness(
        val polls: Int, val disconnected: Int, val incomplete: Int, val failures: Int,
        val lastFailure: Throwable?, val ready: Ready?, val durationNanos: Long,
    )
    data class Result(
        val status: Status, val actual: CodecState?, val reason: Reason,
        val qualityObservation: CodecState? = actual, val stageError: Throwable? = null,
    )

    interface Host {
        @Throws(Exception::class)
        fun associated(): Boolean
        @Throws(Exception::class)
        fun snapshot(): Ready
        fun readinessStarted() = Unit
        fun readinessFinished(evidence: Readiness) = Unit
        fun failed(error: Throwable) = Unit
        /** Report explicit disconnection during write preparation, before setter authorization. */
        fun operation(authorize: () -> Boolean, onWriteDisconnected: () -> Unit): ApplyEngine.Device
    }

    fun restore(
        target: CodecRequest, host: Host, claim: BooleanSupplier, runtimeCurrent: BooleanSupplier, current: BooleanSupplier,
    ): Result {
        var claimed: Boolean? = null
        var writeDisconnected = false
        fun stillCurrent() = !writeDisconnected && claimed != false && current.asBoolean
        fun authorize(): Boolean {
            if (claimed != null) return stillCurrent()
            if (writeDisconnected || !runtimeCurrent.asBoolean) return false
            // The first claim rechecks persisted eligibility. After it commits, don't wait for Room again
            // before setter admission. Later stages still need the full check above.
            claimed = false // A thrown claim may already have committed; don't retry it.
            claimed = claim.asBoolean
            return claimed == true && runtimeCurrent.asBoolean
        }

        val result = try {
            val device = host.operation(::authorize) { writeDisconnected = true }
            restoreCurrent(target, host, device, ::stillCurrent)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            cancelled()
        } catch (_: CancellationException) {
            cancelled()
        } catch (failure: Exception) {
            host.failed(failure)
            Result(Status.FAILED, null, Reason.EXCEPTION)
        } catch (failure: LinkageError) {
            host.failed(failure)
            Result(Status.FAILED, null, Reason.EXCEPTION)
        }
        // Natural no-write outcomes also settle this connection, but cancellation does not.
        return if (result.status != Status.CANCELLED && authorize()) result else cancelled()
    }

    private fun restoreCurrent(
        target: CodecRequest, host: Host, device: ApplyEngine.Device, current: () -> Boolean,
    ): Result {
        if (!current()) return cancelled()
        if (!host.associated()) return Result(Status.FAILED, null, Reason.ASSOCIATION_MISSING)

        val started = System.nanoTime()
        host.readinessStarted()
        var polls = 0
        var disconnected = 0
        var incomplete = 0
        var failures = 0
        var lastFailure: Throwable? = null
        var ready: Ready? = null
        try {
            for (index in 0 until 20) {
                if (!current()) return cancelled()
                polls++
                val read = try {
                    if (!device.connected()) {
                        disconnected++
                        null
                    } else host.snapshot().takeIf {
                        (it.actual != null && it.capabilities.isNotEmpty()).also { complete ->
                            if (!complete) incomplete++
                        }
                    }
                } catch (failure: SecurityException) {
                    throw failure
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: InterruptedException) {
                    throw failure
                } catch (failure: Exception) {
                    failures++
                    lastFailure = failure
                    null
                }
                if (read != null) {
                    if (!current()) return cancelled()
                    ready = read
                    break
                }
                if (index < 19) pause.await()
            }
            if (ready == null) return if (!current()) cancelled()
            else Result(Status.FAILED, null, Reason.READINESS_TIMEOUT)
        } finally {
            host.readinessFinished(Readiness(polls, disconnected, incomplete, failures, lastFailure, ready, System.nanoTime() - started))
        }
        return restoreReady(target, device, current, ready)
    }

    private fun restoreReady(target: CodecRequest, device: ApplyEngine.Device, current: () -> Boolean, ready: Ready): Result {
        if (!CodecRules.valid(target, ready.capabilities)) return Result(Status.FAILED, ready.actual, Reason.TARGET_UNSUPPORTED)
        if (CodecRules.matches(target, ready.actual)) return Result(Status.MATCHED, ready.actual, Reason.ALREADY_MATCHED)
        val result = if (ready.direct) engine.applyForRestore(device, target, ready.actual, current)
        else engine.apply(device, target, ready.actual, current = current)
        val status = when (result.status) {
            ApplyEngine.Status.VERIFIED -> Status.VERIFIED
            ApplyEngine.Status.DIFFERENT -> Status.DIFFERENT
            ApplyEngine.Status.UNVERIFIED -> Status.UNVERIFIED
            ApplyEngine.Status.CANCELLED -> return cancelled()
        }
        val reason = when (result.issue) {
            ApplyEngine.Issue.LHDC_TAG_UNAVAILABLE -> Reason.LHDC_TAG_UNAVAILABLE
            ApplyEngine.Issue.CONTINUATION_EXCEPTION -> Reason.CONTINUATION_EXCEPTION
            ApplyEngine.Issue.NO_WRITE -> Reason.NO_WRITE
            null -> Reason.VERIFICATION
        }
        return Result(status, result.stageOutput.takeIf { reason == Reason.VERIFICATION }, reason,
            qualityObservation = result.actual ?: ready.actual, stageError = result.stageError)
    }

    private fun cancelled() = Result(Status.CANCELLED, null, Reason.INVALIDATED)
}
