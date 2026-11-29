// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Consent is followed by a second check; only a current operation can continue. */
internal class AssociationFlow(private val current: () -> Boolean, private val host: Host) {
    interface Host {
        fun inspect(result: (Boolean) -> Unit)
        fun associate(success: () -> Unit)
        fun authorized()
        fun failed()
    }

    private enum class Phase { NEW, CHECKING, ASSOCIATING, VERIFYING, DONE }
    private var phase = Phase.NEW

    fun start() {
        if (phase != Phase.NEW || !current()) return
        phase = Phase.CHECKING
        host.inspect { checked(Phase.CHECKING, it) }
    }

    private fun checked(expected: Phase, linked: Boolean) {
        if (phase != expected || !current()) return
        when {
            linked -> {
                phase = Phase.DONE
                host.authorized()
            }
            expected == Phase.VERIFYING -> {
                phase = Phase.DONE
                host.failed()
            }
            else -> {
                phase = Phase.ASSOCIATING
                host.associate {
                    if (phase == Phase.ASSOCIATING && current()) {
                        phase = Phase.VERIFYING
                        host.inspect { checked(Phase.VERIFYING, it) }
                    }
                }
            }
        }
    }
}
