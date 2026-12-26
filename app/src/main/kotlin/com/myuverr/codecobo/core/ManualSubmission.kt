// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.core.ApplyEngine.Status
import java.util.concurrent.CancellationException

/** Reads before submission; SAVE does not write Bluetooth parameters. */
internal class ManualSubmission(private val engine: ApplyEngine = ApplyEngine()) {
    enum class Path { CANCELLED_BEFORE_APPLY, ALREADY_MATCHED, SAVE_ONLY_OUTPUT_CHANGED, APPLY_ENGINE }

    data class Result(val path: Path, val outcome: ApplyEngine.Result)

    fun execute(device: ApplyEngine.ReadableDevice, target: CodecRequest, intent: SubmissionIntent,
        saved: CodecRequest? = null, current: () -> Boolean): Result {
        fun cancelled() = Result(Path.CANCELLED_BEFORE_APPLY, ApplyEngine.Result.cancelled())
        if (!current() || !device.connected()) return cancelled()
        val actual = try {
            device.read()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return cancelled()
        } catch (_: CancellationException) {
            return cancelled()
        } catch (failure: Exception) {
            if (!intent.applies) throw failure
            null
        }
        if (!current() || !device.connected()) return cancelled()
        if (CodecRules.matches(target, actual)) return Result(Path.ALREADY_MATCHED,
            ApplyEngine.Result(Status.VERIFIED, actual, "Actual output verified"))
        if (!intent.applies) return Result(Path.SAVE_ONLY_OUTPUT_CHANGED,
            ApplyEngine.Result(Status.DIFFERENT, actual, "Actual output changed; not saved or applied"))
        return Result(Path.APPLY_ENGINE, engine.apply(device, target, actual, saved, current = current))
    }
}
