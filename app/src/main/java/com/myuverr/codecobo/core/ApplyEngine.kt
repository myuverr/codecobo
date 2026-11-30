// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Verifies every write by bounded readback, including LHDC V5's tag negotiation. */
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
        /** Returns the submitted request, or null if a required LHDC tag cannot be encoded. */
        @Throws(Exception::class)
        fun write(request: CodecRequest): CodecRequest?
        fun sessionLhdcTag(id: CodecId): Long? = null
        /** The latest observable output. */
        @Throws(Exception::class)
        fun read(): CodecState?
        /** Output the stack reported after the preceding write; a report from before it cannot confirm it. */
        @Throws(Exception::class)
        fun readBack(): CodecState?
    }

    fun interface Pause {
        @Throws(InterruptedException::class)
        fun await()
    }

    fun apply(
        device: Device,
        target: CodecRequest,
        before: CodecState?,
        saved: CodecRequest? = null,
        current: () -> Boolean,
    ): Result {
        if (!current()) return Result.cancelled()
        val quality = target.lhdcQuality ?: return writeAndRead(device, target, current).result
        if (quality.codec == LhdcCodec.V34) return writeAndRead(
            device, target.copy(lhdcQuality = quality.copy(tag = LhdcCodec.STANDARD_TAG)), current,
        ).result

        val activeTag = target.observedLhdcTag(before)
        val prepared = target.withLhdcTag(before, device.sessionLhdcTag(target.id), saved)
        val firstTag = prepared.lhdcQuality?.tag
        if (firstTag != null) {
            val (first, sentTag) = writeAndRead(device, prepared, current)
            if (first.status == Status.CANCELLED || first.status == Status.VERIFIED) return first

            val observed = first.actual
            val newTag = target.observedLhdcTag(observed)
            if (newTag != null && newTag != sentTag) {
                return finishQuality(device, target.withLhdcTag(observed), current, observed)
            }

            // A rejected hint can fall back to the ordinary switch only while another codec is active.
            if (activeTag != null || sentTag != firstTag || !target.isSwitchFrom(observed ?: before)) return first
        } else if (!target.isSwitchFrom(before)) {
            return missingTag(before)
        }

        val ordinary = target.copy(lhdcQuality = null)
        val switched = writeAndRead(device, ordinary, current) {
            CodecRules.matches(ordinary, it) && target.observedLhdcTag(it) != null
        }.result
        val actual = switched.actual
        if (switched.status != Status.VERIFIED) {
            return if (CodecRules.matches(ordinary, actual)) missingTag(actual) else switched
        }
        if (CodecRules.matches(target, actual)) return switched
        return finishQuality(device, target.withLhdcTag(actual), current, actual)
    }

    private fun CodecRequest.isSwitchFrom(actual: CodecState?): Boolean =
        actual?.id?.key?.let { it != id.key } == true

    private fun missingTag(actual: CodecState?) =
        Result(Status.UNVERIFIED, actual, "LHDC quality tag is unavailable or invalid")

    private fun finishQuality(device: Device, target: CodecRequest, current: () -> Boolean, observed: CodecState?): Result {
        val result = try {
            writeAndRead(device, target, current).result
        } catch (failure: InterruptedException) {
            throw failure
        } catch (failure: Exception) {
            Result(Status.UNVERIFIED, null, failure.toString())
        } catch (failure: LinkageError) {
            Result(Status.UNVERIFIED, null, failure.toString())
        }
        if (!current() || result.status == Status.CANCELLED) return Result.cancelled()
        return result.copy(actual = result.actual ?: observed)
    }

    private data class Attempt(val result: Result, val sentTag: Long? = null)

    private fun writeAndRead(
        device: Device,
        target: CodecRequest,
        current: () -> Boolean,
        matches: (CodecState) -> Boolean = { CodecRules.matches(target, it) },
    ): Attempt {
        if (!current() || !device.connected() || !current()) return Attempt(Result.cancelled())
        val submitted = device.write(target) ?: return Attempt(
            if (current()) missingTag(null) else Result.cancelled(),
        )
        val sentTag = submitted.lhdcQuality?.tag
        var actual: CodecState? = null
        var error = "No verifiable state returned"
        repeat(6) {
            pause.await()
            if (!current() || !device.connected()) return Attempt(Result.cancelled())
            val observed = try {
                device.readBack()
            } catch (failure: InterruptedException) {
                throw failure
            } catch (failure: Exception) {
                error = failure.toString()
                null
            }
            if (!current()) return Attempt(Result.cancelled())
            if (observed != null) {
                actual = observed
                if (matches(observed)) return Attempt(Result(Status.VERIFIED, observed, "Applied and verified"), sentTag)
            }
        }
        val result = if (actual == null) Result(Status.UNVERIFIED, null, error)
            else Result(Status.DIFFERENT, actual, "Negotiated output differs from target")
        return Attempt(result, sentTag)
    }
}
