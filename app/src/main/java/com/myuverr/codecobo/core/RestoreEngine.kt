// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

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

    interface Host : ApplyEngine.Device {
        @Throws(Exception::class)
        fun associated(): Boolean
        @Throws(Exception::class)
        fun snapshot(): Ready
    }

    fun restore(target: CodecRequest, host: Host, current: BooleanSupplier): Result = try {
        restoreCurrent(target, host, current::getAsBoolean)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        cancelled()
    } catch (failure: Exception) {
        failed(failure)
    } catch (failure: LinkageError) {
        failed(failure)
    }

    private fun restoreCurrent(target: CodecRequest, host: Host, current: () -> Boolean): Result {
        if (!current()) return cancelled()
        if (!host.associated()) return Result(Status.FAILED, null,
            "No valid device association; open the app, connect and save. Association is never requested in the background.")

        var last = "A2DP is not ready"
        repeat(20) { index ->
            if (!current()) return cancelled()
            val ready = try {
                check(host.connected()) { "Waiting for the A2DP connection" }
                host.snapshot().also {
                    check(it.actual != null && it.capabilities.isNotEmpty()) {
                        "Waiting for actual output and available capabilities"
                    }
                }
            } catch (failure: SecurityException) {
                throw failure
            } catch (failure: Exception) {
                last = failure.toString()
                null
            }
            if (ready != null) {
                if (!current()) return cancelled()
                return restoreReady(target, host, current, ready)
            }
            if (index < 19) pause.await()
        }
        return if (!current()) cancelled() else Result(Status.FAILED, null, "Device readiness timed out: $last")
    }

    private fun restoreReady(target: CodecRequest, host: Host, current: () -> Boolean, ready: Ready): Result {
        if (!CodecRules.valid(target, ready.capabilities)) return Result(Status.FAILED, ready.actual,
            "Saved combination is unsupported; no automatic submission")
        if (CodecRules.matches(target, ready.actual)) return Result(Status.MATCHED, ready.actual,
            "Actual output already matches; no duplicate submission")
        val result = engine.apply(host, target, ready.actual, current = current)
        if (result.status == ApplyEngine.Status.CANCELLED || !current()) return cancelled()
        return Result(Status.valueOf(result.status.name), result.actual ?: ready.actual, result.detail)
    }

    private fun cancelled() = Result(Status.CANCELLED, null,
        "Connection, profile or operation is no longer current; restore stopped")

    private fun failed(failure: Throwable) =
        Result(Status.FAILED, null, "${failure.javaClass.simpleName}: ${failure.message}")
}
