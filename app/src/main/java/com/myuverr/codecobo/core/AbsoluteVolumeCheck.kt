// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Null means the routing evidence disagrees or cannot identify every routed A2DP device. */
internal fun confirmedA2dpOutputs(
    routed: Set<String?>, connected: Set<String>,
): Set<String>? {
    if (null in routed) return null
    val outputs = routed.filterNotNullTo(linkedSetOf())
    return outputs.takeIf(connected::containsAll)
}

internal enum class VolumeBehavior { VARIABLE, ABSOLUTE, OTHER }

/** Corrects a shared A2DP state only within one already-confirmed routing episode. */
internal class AbsoluteVolumeCheck(private val now: () -> Long, private val wait: suspend (Long) -> Unit) {
    data class Result(
        val reason: String, val writeTimes: List<Long>, val finalBehavior: VolumeBehavior? = null,
        val changedOutputs: Set<String>? = null,
    ) {
        val writes get() = writeTimes.size
        val applicationFailed get() = finalBehavior != null && finalBehavior != VolumeBehavior.VARIABLE
    }

    sealed interface Submission {
        data object Skipped : Submission
        data object Written : Submission
        data object Unavailable : Submission
        data class RouteChanged(val outputs: Set<String>?) : Submission
    }

    suspend fun run(
        outputs: Set<String>, current: () -> Boolean, route: suspend () -> Set<String>?,
        read: suspend () -> VolumeBehavior, submit: suspend (sampleDeadline: Long) -> Submission,
    ): Result {
        require(outputs.isNotEmpty())
        val start = now()
        val writes = mutableListOf<Long>()
        fun result(reason: String, behavior: VolumeBehavior? = null, changed: Set<String>? = null) =
            Result(reason, writes.toList(), behavior, changed)
        suspend fun invalidation(): Result? {
            if (!current()) return result("invalidated")
            val live = route()
            if (!current()) return result("invalidated")
            return if (live == outputs) null else result("route_changed", changed = live)
        }
        for (index in 0 until samplePoints.lastIndex) {
            val remaining = start + samplePoints[index] - now()
            if (index != 0 && remaining < 0) continue
            if (remaining > 0) wait(remaining)
            val deadline = start + samplePoints[index + 1]
            if (now() >= deadline) continue
            invalidation()?.let { return it }
            if (writes.size < writeBudget && read() == VolumeBehavior.ABSOLUTE) {
                val attemptedAt = now()
                if (!current() || attemptedAt >= deadline) continue
                when (val submitted = submit(deadline)) {
                    Submission.Skipped -> Unit
                    Submission.Written -> writes += attemptedAt - start
                    Submission.Unavailable -> return result("access_unavailable")
                    is Submission.RouteChanged -> return result("route_changed", changed = submitted.outputs)
                }
            }
        }
        (start + samplePoints.last() - now()).takeIf { it > 0 }?.let { wait(it) }
        invalidation()?.let { return it }
        val final = read()
        return invalidation() ?: result(if (final == VolumeBehavior.VARIABLE) "observed_variable" else "not_variable", final)
    }

    companion object {
        private val samplePoints = longArrayOf(0, 100, 300, 650, 1200, 1500) // Last sample is read-only.
        private const val writeBudget = 3
    }
}
