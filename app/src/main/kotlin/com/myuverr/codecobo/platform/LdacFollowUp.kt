// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.sameLdacAudio
import com.myuverr.codecobo.core.sameLdacOutput

/** Bounded evidence from the first deadline query through this operation's follow-up. */
internal class LdacFollowUp<T : Any>(
    private val quality: LdacQuality,
    private val previous: CodecWriteReports<T>.Window,
    private val output: (T) -> CodecState,
) : AutoCloseable {
    data class Sampling(val observations: Long, val privateChanges: Long)

    // All evidence is updated and consumed under the report lock.
    private var last: CodecState? = null
    private var conflict = false
    private var targetSeen = false
    private var observations = 0L
    private var privateChanges = 0L
    private var template: CodecState? = null

    val previousSetterNanos get() = previous.floor

    fun start(): Boolean = previous.watchFollowUp { raw ->
        val state = output(raw)
        if (!LdacQuality.supports(state.id) || last?.sameLdacAudio(state) == false) conflict = true
        when (state.specific.one) {
            quality.code -> targetSeen = true
            0L -> if (targetSeen) conflict = true
            else -> conflict = true
        }
        if (last?.samePrivateWords(state) == false) privateChanges++
        if (template?.samePrivateWords(state) == false) template = null
        last = state
        observations++
    }

    fun prepare(sequence: Long, deadline: CodecState): Sampling? = previous.withFollowUp(sequence) {
        if (conflict || last?.sameLdacAudio(deadline) != true) null else Sampling(observations, privateChanges)
    }

    /** Called just before the preparation query is recorded, not when its Builder later runs. */
    fun sampled(sampling: Sampling, raw: T) {
        val state = output(raw)
        if (sampling.privateChanges == privateChanges &&
            (sampling.observations == observations || last?.samePrivateWords(state) == true)
        ) template = state
    }

    fun canDispatch(sequence: Long, before: CodecState): Boolean = previous.withFollowUp(sequence) {
        !conflict && !targetSeen && template?.let { it.sameLdacAudio(before) && it.specific == before.specific } == true
    } == true

    fun canConfirm(sequence: Long, actual: CodecState, runtimeCurrent: () -> Boolean): Boolean =
        previous.withFollowUp(sequence) {
            !conflict && targetSeen && last?.sameLdacOutput(actual) == true && runtimeCurrent()
        } == true

    override fun close() = previous.stopWatchingFollowUp()

    private fun CodecState.samePrivateWords(other: CodecState): Boolean =
        specific.two == other.specific.two && specific.three == other.specific.three && specific.four == other.specific.four
}
