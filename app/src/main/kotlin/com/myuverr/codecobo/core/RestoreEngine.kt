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
    data class Ready(val actual: CodecState?, val capabilities: List<CodecCapability>)
    data class Result(val status: Status, val actual: CodecState?, val detail: String)

    interface Host {
        @Throws(Exception::class)
        fun associated(): Boolean
        @Throws(Exception::class)
        fun snapshot(): Ready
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
            // before setter admission. Later LHDC stages still need the full check above.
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
            failed(failure)
        } catch (failure: LinkageError) {
            failed(failure)
        }
        // Natural no-write outcomes also settle this connection, but cancellation does not.
        return if (result.status != Status.CANCELLED && authorize()) result else cancelled()
    }

    private fun restoreCurrent(
        target: CodecRequest, host: Host, device: ApplyEngine.Device, current: () -> Boolean,
    ): Result {
        if (!current()) return cancelled()
        if (!host.associated()) return Result(Status.FAILED, null,
            "No valid device association; open the app, connect and save. Association is never requested in the background.")

        var last = "A2DP is not ready"
        repeat(20) { index ->
            if (!current()) return cancelled()
            val ready = try {
                check(device.connected()) { "Waiting for the A2DP connection" }
                host.snapshot().also {
                    check(it.actual != null && it.capabilities.isNotEmpty()) {
                        "Waiting for actual output and available capabilities"
                    }
                }
            } catch (failure: SecurityException) {
                throw failure
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: InterruptedException) {
                throw failure
            } catch (failure: Exception) {
                last = failure.toString()
                null
            }
            if (ready != null) {
                if (!current()) return cancelled()
                return restoreReady(target, device, current, ready)
            }
            if (index < 19) pause.await()
        }
        return if (!current()) cancelled() else Result(Status.FAILED, null, "Device readiness timed out: $last")
    }

    private fun restoreReady(target: CodecRequest, device: ApplyEngine.Device, current: () -> Boolean, ready: Ready): Result {
        if (!CodecRules.valid(target, ready.capabilities)) return Result(Status.FAILED, ready.actual,
            "Saved combination is unsupported; no automatic submission")
        if (CodecRules.matches(target, ready.actual)) return Result(Status.MATCHED, ready.actual,
            "Actual output already matches; no duplicate submission")
        val result = engine.apply(device, target, ready.actual, current = current)
        if (result.status == ApplyEngine.Status.CANCELLED) return cancelled()
        return Result(Status.valueOf(result.status.name), result.actual ?: ready.actual, result.detail)
    }

    private fun cancelled() = Result(Status.CANCELLED, null,
        "Connection, profile or operation is no longer current; restore stopped")

    private fun failed(failure: Throwable) =
        Result(Status.FAILED, null, "${failure.javaClass.simpleName}: ${failure.message}")
}
