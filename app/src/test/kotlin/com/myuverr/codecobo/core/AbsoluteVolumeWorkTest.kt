// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.core.AbsoluteVolumeWork.EditRoute
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AbsoluteVolumeWorkTest {
    @Test fun `confirmed evidence survives idle teardown but not a new route receipt`() = runBlocking {
        val finishWindow = CompletableDeferred<Unit>()
        Fixture(this) { finishWindow.await() }.use { f ->
            val outputs = setOf("A")
            val revision = f.work.routeRevision
            f.work.policyRoute(outputs) { true }
            assertNull(f.work.preferenceRoute.value)
            assertFalse(f.work.recordRoute(outputs, revision, outputs))

            val current = f.work.routeRevision
            assertTrue(f.work.recordRoute(outputs, current, outputs))
            val route = checkNotNull(f.work.preferenceRoute.value)
            f.work.consumePolicyRoute(eligible = true)
            f.work.loadResult(outputs.associateWith { null })
            f.work.attachHost {}
            f.work.reconcile("connection")
            f.take()
            finishWindow.complete(Unit)
            yield()
            assertTrue(f.work.releaseIdleHost())
            f.work.clearRouteObservation() // Ordinary teardown is not a route change.
            assertSame(route, f.work.preferenceRoute.value)
            assertTrue(f.work.recordRoute(outputs, current, outputs))
            assertSame(route, f.work.preferenceRoute.value)

            f.work.policyRoute(setOf(null)) { true }
            assertNull(f.work.preferenceRoute.value)
            f.work.recordRoute(outputs, f.work.routeRevision, outputs)
            assertNotSame(route, f.work.preferenceRoute.value)
            f.work.recordRoute(outputs, f.work.routeRevision)
            assertNull(f.work.preferenceRoute.value)

            f.work.recordRoute(outputs, f.work.routeRevision, outputs)
            f.work.forgetPreferenceRoute()
            assertNull(f.work.preferenceRoute.value)
        }
    }

    @Test fun `a route sampled before saving reserves hosting but cannot admit an edit check`() = runBlocking {
        Fixture(this).use { f ->
            f.work.loadResult(emptyMap())
            assertNotNull(f.work.beginEdit("A", enabled = true))
            f.work.prepareEdit("A", setOf("A"))
            f.work.attachHost {}

            f.work.invalidateRoute()
            f.work.reconcile("active_device_changed", routeChanged = true)
            val check = checkNotNull(f.work.finishEdit("A", mapOf("A" to null)))
            f.work.checkEdit(check, readOutputs = { EditRoute.Sample(setOf("B")) })

            assertEquals(setOf("A"), f.work.preferences.value.saved)
            assertTrue(f.started.tryReceive().isFailure)
            assertFalse(f.work.busy)
        }
    }

    @Test fun `editing an unrouted address does not start a host but a route event still does`() = runBlocking {
        Fixture(this).use { f ->
            val outputs = setOf("B")
            f.work.loadResult(mapOf("B" to null))

            assertNotNull(f.work.beginEdit("A", enabled = true))
            f.work.prepareEdit("A", outputs)
            val check = checkNotNull(f.work.finishEdit("A", mapOf("A" to null, "B" to null)))
            val admission = f.work.checkEdit(check, readOutputs = { EditRoute.Sample(outputs) },
                foreground = { true }, onAdmitted = { error("Not the output of this edit") })
            assertEquals(AbsoluteVolumeWork.EditCheck.EDITED_DEVICE_NOT_ROUTED, admission)
            assertEquals(0, f.serviceStarts)
            assertFalse(f.work.busy)
            f.work.reconcile("media_policy_changed")
            assertEquals(1, f.serviceStarts)
            f.work.attachHost {}
            assertTrue(f.work.current(f.take()))
            assertTrue(f.work.needed(outputs))
        }
    }

    @Test fun `removing one of several routed preferences keeps the current work`() = runBlocking {
        Fixture(this).use { f ->
            val routed = setOf("A", "B")
            f.work.loadResult(routed.associateWith { null })
            f.work.attachHost {}
            f.work.reconcile("connection")
            val window = f.take().apply { outputs = routed }

            assertNotNull(f.work.beginEdit("A", enabled = false))
            assertNull(f.work.finishEdit("A", mapOf("B" to null)))
            assertTrue(f.work.current(window))
            assertTrue(f.work.needed(routed))
        }
    }

    @Test fun `revocation during the last blocking readiness probe prevents the commit`() = runBlocking {
        Fixture(this).use { f ->
            f.work.loadResult(setOf("A").associateWith { null })
            f.work.attachHost {}
            f.work.reconcile("connection")
            val window = f.take().apply { outputs = setOf("A") }
            val probing = CompletableDeferred<Unit>()
            val unblock = CountDownLatch(1)
            val submission = async {
                f.work.submit(window, setOf("A"), window.deadline, f.work.routeRevision, Dispatchers.IO,
                    ready = {
                        probing.complete(Unit)
                        check(unblock.await(5, TimeUnit.SECONDS))
                        true
                    },
                    route = { setOf("A") },
                    proofCurrent = { true },
                    disable = { error("Restored demand cannot authorize the revoked window") })
            }
            try {
                withTimeout(5_000) { probing.await() }
                assertNotNull(f.work.beginEdit("A", enabled = false))
                assertFalse(f.work.needed(setOf("A")))
                f.completeEdit("A", null, setOf("A"))
                assertTrue(f.work.needed(setOf("A")))
                assertNotSame(window, f.take())
            } finally {
                unblock.countDown()
            }
            assertEquals(AbsoluteVolumeCheck.Submission.Skipped, withTimeout(5_000) { submission.await() })
        }
    }

    @Test fun `submission rechecks the media route after readiness even without a route event`() = runBlocking {
        Fixture(this).use { f ->
            f.work.loadResult(setOf("A").associateWith { null })
            f.work.attachHost {}
            f.work.reconcile("connection")
            val routed = setOf("A")
            val window = f.take().apply { outputs = routed }
            var currentRoute = routed
            val result = f.work.submit(window, routed, window.deadline, f.work.routeRevision, Dispatchers.IO,
                ready = { currentRoute = emptySet(); true },
                route = { currentRoute },
                proofCurrent = { true },
                disable = { error("A is no longer the media route") })
            assertEquals(AbsoluteVolumeCheck.Submission.RouteChanged(emptySet()), result)
        }
    }

    @Test fun `policy callback invalidates old proof even if the route returns before owner reconciliation`() = runBlocking {
        Fixture(this).use { f ->
            val a = setOf("A")
            f.work.loadResult(a.associateWith { null })
            f.work.attachHost {}
            f.work.reconcile("connection")
            val window = f.take().apply { outputs = a }
            val proof = f.work.routeRevision
            assertTrue(f.work.recordRoute(a, proof))
            val result = f.work.submit(window, a, window.deadline, proof, Dispatchers.IO,
                ready = { true },
                route = {
                    // Callback receipts occur before the main-thread handler runs.
                    f.work.policyRoute(setOf("B")) { true }
                    f.work.policyRoute(a) { true }
                    a
                },
                proofCurrent = { true },
                disable = { error("the original route proof must not be revived") })
            assertEquals(AbsoluteVolumeCheck.Submission.Skipped, result)
        }
    }

    @Test fun `proxy evidence cannot commit after the last route read invalidates its binding`() = runBlocking {
        Fixture(this).use { f ->
            val a = setOf("A")
            f.work.loadResult(a.associateWith { null })
            f.work.attachHost {}
            f.work.reconcile("connection")
            val window = f.take()
            var proxyGeneration = 1L
            val sampled = proxyGeneration
            val result = f.work.submit(window, a, window.deadline, f.work.routeRevision, Dispatchers.IO,
                ready = { true },
                route = {
                    // The repository has published the loss, but its main-thread notice hasn't run.
                    proxyGeneration++
                    a
                },
                proofCurrent = { proxyGeneration == sampled },
                disable = { error("a stale proxy cannot prove the still-routed address") })
            assertEquals(AbsoluteVolumeCheck.Submission.Skipped, result)
        }
    }

    @Test fun `a late save requests a replacement host from the visible Activity without risking the preference`() = runBlocking {
        for (hostAllowed in listOf(true, false)) {
            Fixture(this).use { f ->
                f.work.loadResult(emptyMap())
                assertNotNull(f.work.beginEdit("A", enabled = true))
                f.work.prepareEdit("A", setOf("A"))
                val preparationHost = f.work.attachHost {}
                f.time = 3_000
                preparationHost.close()
                f.hostAllowed = hostAllowed

                f.completeEdit("A", mapOf("A" to null), setOf("A"), foreground = true)
                assertEquals(2, f.serviceStarts)
                assertEquals(setOf("A"), f.work.preferences.value.saved)
                assertTrue(f.started.tryReceive().isFailure)
                if (hostAllowed) {
                    f.work.attachHost {}
                    assertTrue(f.work.current(f.take()))
                }
            }
        }
    }

    @Test fun `a user edit requests service before storage and waits for service before any check`() = runBlocking {
        Fixture(this).use { f ->
            f.work.loadResult(emptyMap())
            assertNotNull(f.work.beginEdit("A", enabled = true))
            f.work.prepareEdit("A", setOf("A"))
            assertEquals(1, f.serviceStarts)

            // The UI is no longer involved when storage completes and the service receives its start.
            f.completeEdit("A", mapOf("A" to null), setOf("A"))
            assertEquals(1, f.serviceStarts)
            assertTrue(f.started.tryReceive().isFailure)
            f.work.attachHost {}
            val window = f.take()
            assertTrue(f.work.current(window))
            assertEquals("A", window.editAddress)
            f.work.reconcile("media_policy_changed")
            assertNull(window.editAddress)
            assertNull(window.edit)
            assertTrue(f.work.needed(setOf("A")))
        }
    }

    @Test fun `a suspended edit check cannot claim a later preference for the same address`() = runBlocking {
        Fixture(this).use { f ->
            f.work.loadResult(emptyMap())
            assertNotNull(f.work.beginEdit("A", enabled = true))
            val first = checkNotNull(f.work.finishEdit("A", mapOf("A" to null)))
            val reading = CompletableDeferred<Unit>()
            val outputs = CompletableDeferred<Set<String>>()
            val old = async {
                f.work.checkEdit(first, { reading.complete(Unit); EditRoute.Sample(outputs.await()) }, foreground = { true })
            }
            withTimeout(5_000) { reading.await() }

            assertNotNull(f.work.beginEdit("A", enabled = false))
            assertNull(f.work.finishEdit("A", emptyMap()))
            assertNotNull(f.work.beginEdit("A", enabled = true))
            val latest = checkNotNull(f.work.finishEdit("A", mapOf("A" to null)))
            outputs.complete(setOf("A"))
            old.await()

            assertFalse(f.work.busy)
            assertEquals(0, f.serviceStarts)
            f.work.checkEdit(latest, { EditRoute.Sample(setOf("A")) }, foreground = { true })
            assertEquals(1, f.serviceStarts)
            f.work.attachHost {}
            assertEquals("A", f.take().editAddress)
        }
    }

    @Test fun `a route edge after the last sample receives a bounded successor`() = runBlocking {
        val tail = CompletableDeferred<Unit>()
        val finishSuccessor = CompletableDeferred<Unit>()
        Fixture(this) { task ->
            if (task.reason == "initial") tail.await() else finishSuccessor.await()
        }.use { f ->
            f.work.loadResult(mapOf("A" to null))
            f.work.attachHost {}
            f.work.reconcile("initial")
            val first = f.take()
            val before = f.work.routeRevision
            assertTrue(f.work.recordRoute(emptySet(), before, emptySet()))
            f.time = 2_000
            f.work.invalidateRoute()
            f.work.reconcile("media_edge", routeChanged = true)
            assertFalse(f.work.recordRoute(setOf("A"), before, setOf("A")))
            f.time = first.deadline + 1
            tail.complete(Unit)

            val successor = f.take()
            assertEquals("media_edge", successor.reason)
            assertTrue(f.work.current(successor))
            finishSuccessor.complete(Unit)
            yield()
            assertFalse(f.work.busy)
            assertTrue(f.started.tryReceive().isFailure)
        }
    }

    @Test fun `an edit window cannot cover a policy receipt for another saved output`() = runBlocking {
        val exitEdit = CompletableDeferred<Unit>()
        Fixture(this) { task -> if (task.editAddress == "B") exitEdit.await() else awaitCancellation() }.use { f ->
            f.work.loadResult(mapOf("A" to null))
            f.work.attachHost {}
            assertNotNull(f.work.beginEdit("B", enabled = true))
            f.completeEdit("B", mapOf("A" to null, "B" to null), setOf("B"))
            val edit = f.take()
            assertEquals("B", edit.editAddress)

            val routed = setOf("A")
            assertTrue(f.work.policyRoute(routed) { true })
            assertTrue(f.work.recordRoute(routed, f.work.routeRevision, routed))
            exitEdit.complete(Unit)
            yield()
            assertFalse(f.work.current(edit))
            f.work.consumePolicyRoute(eligible = true)
            val general = f.take()
            assertNull(general.editAddress)
            assertTrue(f.work.current(general))
        }
    }

    @Test fun `an accepted route receipt keeps the idle host until a fresh window can consume it`() = runBlocking {
        Fixture(this).use { f ->
            val outputs = setOf("A")
            f.work.loadResult(mapOf("A" to null))
            f.work.attachHost {}
            val before = f.work.routeRevision
            assertTrue(f.work.recordRoute(emptySet(), before, emptySet()))
            assertTrue(f.work.policyRoute(outputs) { f.work.hosted })
            assertFalse(f.work.policyRoute(emptySet(), before) { f.work.hosted })
            assertFalse(f.work.releaseIdleHost())
            f.work.consumePolicyRoute(eligible = true)
            assertTrue(f.work.current(f.take()))
            assertEquals(0, f.serviceStarts)
            assertFalse(f.work.policyRoute(outputs) { f.work.hosted })

            assertTrue(f.work.policyRoute(setOf("B")) { f.work.hosted })
            f.work.cancel("access_changed")
            assertTrue(f.work.releaseIdleHost())
            assertFalse(f.work.policyRoute(emptySet()) { f.work.hosted })
        }
    }

    @Test fun `while a stale call unwinds only the latest route survives with its own deadline`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        Fixture(this) { task ->
            if (task.reason == "initial_A") withContext(NonCancellable) { release.await() } else awaitCancellation()
        }.use { f ->
            try {
                f.work.loadResult(setOf("A", "B").associateWith { null })
                f.work.attachHost {}
                f.work.reconcile("initial_A")
                val initial = f.take()
                f.time = 1_000
                f.work.reconcile("route_B", newEpisode = true)
                f.time = 2_000
                f.work.reconcile("route_A", newEpisode = true)
                assertFalse(f.work.current(initial))
                assertTrue(f.started.tryReceive().isFailure)
                f.time = initial.deadline + 1
            } finally {
                release.complete(Unit)
            }
            val current = f.take()
            assertEquals("route_A", current.reason)
            assertTrue(f.work.current(current))
        }
    }

    private class Fixture(parent: CoroutineScope, run: suspend (AbsoluteVolumeWork.Window) -> Unit = { awaitCancellation() }) :
        AutoCloseable {
        private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        val started = Channel<AbsoluteVolumeWork.Window>(Channel.UNLIMITED)
        var time = 0L
        var serviceStarts = 0
        var hostAllowed = true
        val work = AbsoluteVolumeWork(scope, { time }, { serviceStarts++; hostAllowed }, {
            started.send(it)
            run(it)
        }, { _, _ -> })

        suspend fun completeEdit(
            address: String, records: Map<String, String?>?, outputs: Set<String>, foreground: Boolean = false,
        ) {
            val check = checkNotNull(work.finishEdit(address, records))
            work.checkEdit(check, { EditRoute.Sample(outputs) }, foreground = { foreground })
        }

        suspend fun take() = withTimeout(5_000) { started.receive() }
        override fun close() { scope.cancel() }
    }
}
