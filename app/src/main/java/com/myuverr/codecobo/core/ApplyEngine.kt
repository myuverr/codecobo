// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Applies once, then performs bounded readback. */
class ApplyEngine(private val pause: Pause) {
    enum class Status { VERIFIED, DIFFERENT, UNVERIFIED, CANCELLED }

    data class Result(val status: Status, val actual: CodecState?, val detail: String) {
        companion object {
            internal fun cancelled() = Result(Status.CANCELLED, null, "Device or operation is no longer current")
        }
    }

    interface Device {
        @Throws(Exception::class)
        fun connected(): Boolean
        @Throws(Exception::class)
        fun write(request: CodecRequest)
        @Throws(Exception::class)
        fun read(): CodecState?
    }

    fun interface Pause {
        @Throws(InterruptedException::class)
        fun await()
    }

    fun apply(device: Device, target: CodecRequest, current: () -> Boolean): Result {
        if (!current() || !device.connected() || !current()) return Result.cancelled()
        device.write(target)
        var actual: CodecState? = null
        var error = "No verifiable state returned"
        repeat(6) {
            pause.await()
            if (!current() || !device.connected()) return Result.cancelled()
            actual = try {
                device.read()
            } catch (failure: Exception) {
                error = failure.toString()
                null
            }
            if (CodecRules.matches(target, actual)) return Result(Status.VERIFIED, actual, "Applied and verified")
        }
        return if (actual == null) Result(Status.UNVERIFIED, null, error)
        else Result(Status.DIFFERENT, actual, "Negotiated output differs from target; no automatic rewrite")
    }
}
