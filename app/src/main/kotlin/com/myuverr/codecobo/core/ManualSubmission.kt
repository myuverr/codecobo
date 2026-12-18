// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.core.ApplyEngine.Result
import com.myuverr.codecobo.core.ApplyEngine.Status

/** Reads before submission; SAVE does not write Bluetooth parameters. */
class ManualSubmission(private val engine: ApplyEngine = ApplyEngine()) {
    fun execute(device: ApplyEngine.ReadableDevice, target: CodecRequest, intent: SubmissionIntent,
        saved: CodecRequest? = null, current: () -> Boolean): Result {
        if (!current() || !device.connected()) return Result.cancelled()
        val actual = try {
            device.read()
        } catch (failure: Exception) {
            if (!intent.applies) throw failure
            null
        }
        if (!current() || !device.connected()) return Result.cancelled()
        if (CodecRules.matches(target, actual)) return Result(Status.VERIFIED, actual, "Actual output verified")
        if (!intent.applies) return Result(Status.DIFFERENT, actual, "Actual output changed; not saved or applied")
        return engine.apply(device, target, actual, saved, current = current)
    }
}
