// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import android.content.IntentSender
import android.os.Handler
import android.os.Process
import com.myuverr.codecobo.controller.AssociationAccess.Attempt
import com.myuverr.codecobo.controller.AssociationAccess.Request
import com.myuverr.codecobo.controller.AssociationAccess.Stop
import com.myuverr.codecobo.platform.BluetoothRepository
import com.myuverr.codecobo.platform.CompanionAssociations
import com.myuverr.codecobo.platform.ConsentResult
import com.myuverr.codecobo.platform.DiagnosticOperation
import com.myuverr.codecobo.platform.ShizukuBridge
import com.myuverr.codecobo.platform.ShizukuBridge.AssociationAttempt
import java.util.concurrent.Executor

/** Runs CDM reads and requests at the platform boundary; their continuations run on main. */
internal class AssociationPlatform(
    private val main: Handler,
    private val worker: Executor,
    private val bluetooth: BluetoothRepository,
    private val associations: CompanionAssociations,
    private val shizuku: ShizukuBridge,
    private val launchConsent: LaunchAssociationConsent,
) {
    fun attempt(address: String, connectionGeneration: Long?, diagnostic: DiagnosticOperation): Attempt = object : Attempt {
        override fun inspect(result: (Boolean?, String) -> Unit) {
            diagnostic.event("association.check_started")
            worker.execute {
                var errorDetail = ""
                val observation = try {
                    val nearby = bluetooth.hasPermission()
                    diagnostic.event("association.permission_checked") { flag("nearby", nearby) }
                    check(nearby) { "Nearby devices permission required" }
                    if (connectionGeneration != null) {
                        val connected = bluetooth.connected(address)
                        val sameGeneration = connected && bluetooth.connectionGeneration == connectionGeneration
                        diagnostic.event("association.connection_checked") {
                            flag("connected", connected); flag("same_generation", sameGeneration.takeIf { connected })
                        }
                        check(sameGeneration) { "Device connection changed" }
                    }
                    associations.association(address).also { observed ->
                        diagnostic.event("association.check_returned") { choice("result", observed) }
                    }
                } catch (error: Exception) {
                    diagnostic.failure("association.check_failed", error)
                    errorDetail = error.toString()
                    null
                } catch (error: LinkageError) {
                    diagnostic.failure("association.check_failed", error)
                    errorDetail = error.toString()
                    null
                }
                main.post {
                    when (observation) {
                        CompanionAssociations.Observation.ASSOCIATED -> result(true, "")
                        CompanionAssociations.Observation.NO_NORMAL_MATCH -> result(false, "")
                        else -> result(null, observation?.name ?: errorDetail)
                    }
                }
            }
        }

        override fun request(owner: Request, finish: (Stop?, String) -> Unit) =
            requestAssociation(owner, diagnostic, finish)
    }

    private fun requestAssociation(owner: Request, diagnostic: DiagnosticOperation, finish: (Stop?, String) -> Unit) {
        val address = owner.address
        if (owner.useShizuku) {
            diagnostic.event("association.shizuku_requested")
            shizuku.associate(Process.myUid() / 100000, address, diagnostic,
                canPrepare = { owner.canRequest() && owner.canDispatch() }, tryDispatch = owner::tryDispatch) { attempt ->
                diagnostic.event("association.shizuku_returned") {
                    flag("needs_verification", attempt is AssociationAttempt.NeedsVerification)
                }
                when (attempt) {
                    AssociationAttempt.Unavailable -> finish(Stop.SHIZUKU_UNAVAILABLE, "")
                    AssociationAttempt.Interrupted -> finish(Stop.INTERRUPTED, "")
                    is AssociationAttempt.NeedsVerification -> finish(null, attempt.diagnostic)
                }
            }
        } else {
            if (!owner.tryDispatch()) {
                finish(Stop.INTERRUPTED, "")
                return
            }
            val timeout = Runnable { finish(Stop.TIMED_OUT, "") }
            owner.clearTimeout = { main.removeCallbacks(timeout) }
            main.postDelayed(timeout, 120_000)
            diagnostic.event("association.system_requested")
            val receipt = CompanionAssociations.PromptResult { result, detail ->
                finish(when (result) {
                    ConsentResult.ACCEPTED -> null
                    ConsentResult.CANCELLED -> Stop.ASSOCIATION_CANCELLED
                    ConsentResult.FAILED -> Stop.ASSOCIATION_FAILED
                    ConsentResult.LAUNCH_FAILED -> Stop.ASSOCIATION_START_FAILED
                }, detail)
            }
            try {
                associations.request(address, diagnostic, pending = { sender ->
                    if (owner.open) receipt.launch { complete ->
                        if (!owner.canRequest()) finish(Stop.INTERRUPTED, "") else {
                            // Once Android shows consent, a user may take longer than the request timeout.
                            owner.clearTimeout?.invoke()
                            diagnostic.event("association.system_consent_ready")
                            launchConsent(address, sender, complete)
                        }
                    }
                }, failed = receipt::failedBeforeLaunch)
            } catch (error: RuntimeException) {
                diagnostic.failure("association.system_request_failed", error)
                finish(Stop.ASSOCIATION_START_FAILED, error.toString())
            } catch (error: LinkageError) {
                diagnostic.failure("association.system_request_failed", error)
                finish(Stop.ASSOCIATION_START_FAILED, error.toString())
            }
        }
    }
}

internal typealias LaunchAssociationConsent = (address: String, sender: IntentSender, result: (ConsentResult) -> Unit) -> Unit
