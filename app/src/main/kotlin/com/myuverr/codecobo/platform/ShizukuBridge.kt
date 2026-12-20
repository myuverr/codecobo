// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import com.myuverr.codecobo.core.OperationGate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import rikka.shizuku.Shizuku

/** Handles Shizuku permission and binding on main; runs association IPC on a serial worker. */
internal class ShizukuBridge(context: Context, private val changed: () -> Unit) : AutoCloseable {
    enum class PermissionResult { GRANTED, NOT_GRANTED, UNAVAILABLE, NO_RESULT }

    /** Command diagnostics are not proof that Android created an association. */
    sealed interface AssociationAttempt {
        data object Unavailable : AssociationAttempt
        data class NeedsVerification(val diagnostic: String) : AssociationAttempt
    }

    data class ServerObservation(val alive: Boolean, val legacyApi: Boolean?, val apiVersion: Int?) {
        val supported: Boolean? get() = if (!alive || legacyApi == true) false else apiVersion?.let { it >= 13 }

        fun authorized(platformPermission: () -> Boolean?): Boolean? =
            when (val support = supported) {
                true -> platformPermission()
                else -> support
            }
    }

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val jobs = OperationGate()
    private val args = Shizuku.UserServiceArgs(ComponentName(context, AssociationUserService::class.java))
        .tag("codec-association-user-${Process.myUid() / 100_000}")
        .version(2)
        .daemon(false)
        .processNameSuffix("association")
        .debuggable(false)

    @Volatile private var closed = false
    private var permissionCode = 0
    private var permissionCompletion: ((PermissionResult) -> Unit)? = null
    private val permissionTimeout = Runnable { finishPermission(PermissionResult.NO_RESULT) }
    private var service: IAssociationService? = null
    private var pending: ((IAssociationService) -> Unit)? = null
    private var completion: ((AssociationAttempt) -> Unit)? = null
    private var binding = false

    private val received = Shizuku.OnBinderReceivedListener(::notifyChanged)
    private val died = Shizuku.OnBinderDeadListener {
        main.post {
            service = null
            binding = false
            jobs.invalidate()
            finishPermission(PermissionResult.UNAVAILABLE)
            finishAssociation("Shizuku API connection lost")
        }
    }
    private val permission = Shizuku.OnRequestPermissionResultListener { code, result ->
        main.post {
            if (code != permissionCode || permissionCompletion == null || closed) return@post
            val outcome = when {
                result != PackageManager.PERMISSION_GRANTED -> PermissionResult.NOT_GRANTED
                ready() -> PermissionResult.GRANTED
                else -> PermissionResult.UNAVAILABLE
            }
            finishPermission(outcome)
        }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (closed || !binding) return
            binding = false
            val remote = IAssociationService.Stub.asInterface(binder)
            service = remote
            if (remote == null) {
                finishAssociation("Shizuku API user service unavailable")
            } else {
                dispatchPending(remote)
                notifyChanged()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            binding = false
            finishAssociation("Shizuku API user service disconnected")
        }
    }

    init {
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(died)
        Shizuku.addRequestPermissionResultListener(permission)
    }

    private fun notifyChanged() {
        main.post { if (!closed) changed() }
    }

    fun ready(): Boolean = authorized()

    fun requestPermission(callback: (PermissionResult) -> Unit) {
        if (closed || permissionCompletion != null) {
            callback(PermissionResult.NO_RESULT)
            return
        }
        permissionCompletion = callback
        permissionCode = permissionCodes.incrementAndGet()
        try {
            when {
                ready() -> finishPermission(PermissionResult.GRANTED)
                !supported() -> finishPermission(PermissionResult.UNAVAILABLE)
                Shizuku.shouldShowRequestPermissionRationale() -> finishPermission(PermissionResult.NOT_GRANTED)
                else -> {
                    main.postDelayed(permissionTimeout, 120_000)
                    Shizuku.requestPermission(permissionCode)
                }
            }
        } catch (_: RuntimeException) {
            finishPermission(PermissionResult.UNAVAILABLE)
        }
    }

    private fun finishPermission(result: PermissionResult) {
        val callback = permissionCompletion
        cancelPermissionRequest()
        if (!closed) callback?.invoke(result)
        notifyChanged()
    }

    fun cancelPermissionRequest() {
        main.removeCallbacks(permissionTimeout)
        permissionCompletion = null
    }

    fun associate(userId: Int, address: String, trace: DiagnosticOperation, callback: (AssociationAttempt) -> Unit) {
        if (!ready()) {
            callback(AssociationAttempt.Unavailable)
            return
        }
        if (completion != null) {
            callback(AssociationAttempt.NeedsVerification("Another user-service request is running"))
            return
        }
        completion = callback
        val job = jobs.issue()
        pending = { remote ->
            executor.execute {
                if (closed || !jobs.isCurrent(job)) return@execute
                val diagnostic = try {
                    remote.associate(userId, address).orEmpty().also { trace.event("association.shizuku_call_returned") }
                } catch (error: Exception) {
                    trace.failure("association.shizuku_call_failed", error)
                    error.toString()
                }
                main.post {
                    if (jobs.isCurrent(job)) finishAssociation(diagnostic)
                }
            }
        }
        val remote = service?.takeIf { it.asBinder().isBinderAlive }
        if (remote != null) {
            dispatchPending(remote)
        } else {
            try {
                binding = true
                Shizuku.bindUserService(args, connection)
                main.postDelayed({
                    if (!closed && jobs.isCurrent(job) && binding && pending != null) {
                        finishAssociation("Association user-service binding timed out")
                        releaseService()
                    }
                }, 5_000)
            } catch (error: RuntimeException) {
                binding = false
                finishAssociation(error.toString())
            }
        }
        notifyChanged()
    }

    private fun dispatchPending(remote: IAssociationService) {
        val request = pending
        pending = null
        request?.invoke(remote)
    }

    private fun finishAssociation(diagnostic: String) {
        val callback = completion
        completion = null
        pending = null
        if (!closed) callback?.invoke(AssociationAttempt.NeedsVerification(diagnostic))
        notifyChanged()
    }

    fun releaseService() {
        jobs.invalidate()
        pending = null
        completion = null
        binding = false
        service = null
        try {
            if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, connection, true)
        } catch (_: RuntimeException) {
        }
    }

    override fun close() {
        closed = true
        cancelPermissionRequest()
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(died)
        Shizuku.removeRequestPermissionResultListener(permission)
        releaseService()
        executor.shutdownNow()
    }

    companion object {
        private val permissionCodes = AtomicInteger(100)

        fun observeServer(): ServerObservation {
            if (!Shizuku.pingBinder()) return ServerObservation(false, null, null)
            val legacy = Shizuku.isPreV11()
            val version = if (legacy) null else Shizuku.getVersion().takeIf { it >= 0 }
            return ServerObservation(true, legacy, version)
        }

        fun platformPermissionGranted(): Boolean = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

        private fun supported(): Boolean = observeServer().supported == true

        fun authorized(): Boolean = try {
            observeServer().authorized(::platformPermissionGranted) == true
        } catch (_: RuntimeException) {
            false
        }
    }
}
