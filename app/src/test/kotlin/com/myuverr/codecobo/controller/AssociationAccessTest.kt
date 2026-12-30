// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.controller.AssociationAccess.Client
import com.myuverr.codecobo.controller.AssociationAccess.Request
import com.myuverr.codecobo.controller.AssociationAccess.Stop
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssociationAccessTest {
    private val access = AssociationAccess {}
    private val homeTarget = HomeAssociationChecks.Target("A", shizuku = true, shizukuReady = true)

    @Test fun aRealOperationJoiningHomeContinuesExactlyOnceAfterVerification() {
        val checks = HomeAssociationChecks().apply { updateTarget(homeTarget) }
        val check = checkNotNull(checks.start())
        val auto = Attempt("A").apply {
            start(current = { checks.current(check) }, canDispatch = { check.dispatchAllowed }, automatic = { it(null) })
            inspect(false)
        }
        val request = auto.requests.single()
        val real = Attempt("A").apply { start() }
        assertFalse(real.reading)
        assertTrue(real.requests.isEmpty())
        checks.updateTarget(null)

        assertTrue(request.owner.tryDispatch())
        request.complete(null)
        assertEquals(0, real.authorized)
        val verification = real.takeRead()
        verification(true, "")
        verification(true, "")
        assertEquals(1, real.authorized)
        assertEquals(0, auto.authorized)
    }

    @Test fun departedHomeBindingDoesNotRejectARealRequestForAnotherDevice() {
        var homeVisible = true
        val auto = Attempt("A").apply {
            start(current = { homeVisible }, automatic = { it(null) })
            inspect(false)
        }
        val abandoned = auto.requests.single()
        homeVisible = false

        val real = Attempt("B").apply { start(); inspect(false) }
        val request = real.requests.single()
        assertFalse(abandoned.owner.tryDispatch())
        abandoned.complete(null)
        assertEquals(0, real.authorized)
        assertTrue(request.owner.tryDispatch())
        request.complete(null)
        real.inspect(true)
        assertEquals(1, real.authorized)
        assertEquals(0, auto.authorized)
    }

    @Test fun anotherDeviceWaitsForAnExpiredButDispatchedRequestThenRechecks() {
        var current = true
        val earlier = Attempt("A").apply { start(current = { current }); inspect(false) }
        val dispatched = earlier.requests.single()
        assertTrue(dispatched.owner.tryDispatch())
        current = false

        val real = Attempt("B").apply { start() }
        assertFalse(real.reading)
        dispatched.complete(null)
        assertFalse(earlier.reading)
        assertEquals(0, earlier.authorized)

        real.inspect(true)
        assertEquals(1, real.authorized)
        assertTrue(real.requests.isEmpty())
    }

    @Test fun aDelayedHomePreferenceCannotRepeatTheRealRequestsFailedPrompt() {
        for (preferenceFirst in listOf(true, false)) {
            val checks = HomeAssociationChecks().apply { updateTarget(homeTarget.copy(shizuku = false)) }
            val check = checkNotNull(checks.start())
            lateinit var preferenceRead: (Stop?) -> Unit
            var saving = false
            val auto = Attempt("A", shizuku = false).apply {
                start(current = { checks.current(check) }, canRequest = { !saving }, automatic = { preferenceRead = it },
                    onStop = { stop ->
                        if (stop == Stop.INTERRUPTED) checks.requestCheck()
                        checks.finish(check)
                    })
                inspect(false)
            }

            saving = true
            checks.requestCheck()
            val manual = Attempt("A", shizuku = false).apply {
                start(current = { saving }, onStop = {
                    checks.acceptRealResult(check.target)
                    saving = false
                })
                inspect(false)
            }
            val consent = manual.requests.single()
            assertTrue(consent.owner.tryDispatch())
            if (preferenceFirst) preferenceRead(null)
            checks.leftForeground(showingConsent = true)
            consent.complete(Stop.ASSOCIATION_FAILED)
            if (!preferenceFirst) preferenceRead(Stop.AUTOMATIC_PAUSED)

            assertEquals(listOf(Stop.ASSOCIATION_FAILED), manual.stops)
            assertEquals(manual.stops, auto.stops)
            assertTrue(auto.requests.isEmpty())
            assertNull(checks.start())
        }
    }

    @Test fun aDepartedHomesPreferenceReadDoesNotBlockTheNextHomeCheck() {
        lateinit var preferenceRead: (Stop?) -> Unit
        var visible = true
        val auto = Attempt("A").apply {
            start(current = { visible }, automatic = { preferenceRead = it })
            inspect(false)
        }
        visible = false
        preferenceRead(Stop.INTERRUPTED)

        val next = Attempt("B").apply { start(automatic = { it(null) }); inspect(true) }
        assertEquals(1, next.authorized)
        assertTrue(auto.requests.isEmpty())
        assertTrue(auto.stops.isEmpty())
    }

    @Test fun anUnapprovedHomeObserverCannotDispatchForAnInvalidatedRealRequest() {
        lateinit var preferenceRead: (Stop?) -> Unit
        val auto = Attempt("A").apply {
            start(automatic = { preferenceRead = it })
            inspect(false)
        }
        var current = true
        val manual = Attempt("A").apply { start(current = { current }); inspect(false) }
        val request = manual.requests.single()
        current = false
        preferenceRead(Stop.AUTOMATIC_PAUSED)

        assertFalse(request.owner.tryDispatch())
        assertTrue(auto.requests.isEmpty())
    }

    @Test fun queuedDispatchCannotUseTheHomeTargetAfterLosingForeground() {
        val checks = HomeAssociationChecks().apply { updateTarget(homeTarget) }
        val check = checkNotNull(checks.start())
        val auto = Attempt("A").apply {
            start(current = { checks.current(check) }, canDispatch = { check.dispatchAllowed }, automatic = { it(null) })
            inspect(false)
        }
        val request = auto.requests.single().owner
        val worker = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            assertTrue(worker.submit<Boolean>(request::canDispatch).get(5, TimeUnit.SECONDS))
            val queued = worker.submit<Boolean> {
                check(release.await(5, TimeUnit.SECONDS))
                request.tryDispatch()
            }
            checks.leftForeground(showingConsent = false)
            release.countDown()
            assertFalse(queued.get(5, TimeUnit.SECONDS))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun failedAssociationRecheckDoesNotContinue() {
        val real = Attempt("A").apply { start(); inspect(false) }
        val request = real.requests.single()
        assertTrue(request.owner.tryDispatch())
        request.complete(null)
        real.inspect(false)
        assertEquals(listOf(Stop.ASSOCIATION_MISSING), real.stops)
        assertEquals(0, real.authorized)
    }

    @Test fun inspectOnlyReportsMissingWithoutRequestingConsent() {
        val inspectOnly = Attempt("A").apply { start(canRequest = { false }); inspect(false) }
        assertEquals(listOf(Stop.ASSOCIATION_MISSING), inspectOnly.stops)
        assertTrue(inspectOnly.requests.isEmpty())
    }

    private inner class Attempt(private val address: String, private val shizuku: Boolean = true) : AssociationAccess.Attempt {
        val requests = mutableListOf<Pending>()
        val stops = mutableListOf<Stop>()
        var authorized = 0
            private set
        private val reads = ArrayDeque<(Boolean?, String) -> Unit>()
        val reading get() = reads.isNotEmpty()

        fun start(
            current: () -> Boolean = { true },
            canRequest: () -> Boolean = current,
            canDispatch: () -> Boolean = canRequest,
            automatic: (((Stop?) -> Unit) -> Unit)? = null,
            onStop: (Stop) -> Unit = {},
        ) = access.ensure(Client(address, shizuku, this, current, canRequest, canDispatch, automatic,
            onRequesting = {}, onAuthorized = { authorized++ }, onStopped = { stop, _ -> stops += stop; onStop(stop) }))

        override fun inspect(result: (Boolean?, String) -> Unit) { reads += result }
        fun takeRead() = reads.removeFirst()
        fun inspect(associated: Boolean) = takeRead()(associated, "")
        override fun request(owner: Request, finish: (Stop?, String) -> Unit) { requests += Pending(owner, finish) }
    }

    private class Pending(val owner: Request, private val finish: (Stop?, String) -> Unit) {
        fun complete(stop: Stop?) = finish(stop, "")
    }
}
