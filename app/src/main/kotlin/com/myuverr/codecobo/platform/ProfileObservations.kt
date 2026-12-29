// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal sealed class ProfileObservation(val facts: ProfileFacts? = null) {
    data object Unread : ProfileObservation()
    data object Reading : ProfileObservation()
    data object Failed : ProfileObservation()
    data class Ready(private val committed: ProfileFacts) : ProfileObservation(committed)

    val readFailed get() = this == Failed
}

/** Coalesces requests for the first committed snapshot, including retries after failure. */
internal class ProfileObservations {
    private val observation = MutableStateFlow<ProfileObservation>(ProfileObservation.Unread)
    val state = observation.asStateFlow()

    fun request(enqueue: (() -> Unit) -> Boolean, load: () -> Unit) {
        while (true) {
            val previous = observation.value
            if (previous.facts != null || previous == ProfileObservation.Reading) return
            if (observation.compareAndSet(previous, ProfileObservation.Reading)) break
        }
        val accepted = enqueue {
            // Another transaction ahead of this request may already have published the snapshot.
            if (observation.value.facts != null) return@enqueue
            try {
                load()
            } catch (failure: RuntimeException) {
                fail()
                throw failure
            }
        }
        if (!accepted) fail()
    }

    fun publish(facts: ProfileFacts) {
        observation.value = ProfileObservation.Ready(facts)
    }

    private fun fail() = observation.update { if (it == ProfileObservation.Reading) ProfileObservation.Failed else it }
}
