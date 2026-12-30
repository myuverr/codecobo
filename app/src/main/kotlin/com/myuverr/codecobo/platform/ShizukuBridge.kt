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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import rikka.shizuku.Shizuku

/** Handles Shizuku permission and binding on main; runs association IPC on a serial worker. */
internal class ShizukuBridge(context: Context, private val changed: () -> Unit) : AutoCloseable {
    enum class PermissionResult { GRANTED, NOT_GRANTED, UNAVAILABLE, NO_RESULT }

    /** Command diagnostics are not proof that Android created an association. */
    sealed interface AssociationAttempt {
        data object Unavailable : AssociationAttempt
        data object Interrupted : AssociationAttempt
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
    private class Binding(
        val connected: (IAssociationService) -> Unit,
        val failed: (AssociationAttempt) -> Unit,
    )
    private var binding: Binding? = null
    private val bindingTimeout = Runnable {
        if (binding != null) releaseService(AssociationAttempt.NeedsVerification("Association user-service binding timed out"))
    }

    private val received = Shizuku.OnBinderReceivedListener(::notifyChanged)
    private val died = Shizuku.OnBinderDeadListener {
        main.post {
            serviceDisconnected("Shizuku API connection lost")
            finishPermission(PermissionResult.UNAVAILABLE)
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
            val waiting = takeBinding() ?: return
            if (closed) return
            val remote = IAssociationService.Stub.asInterface(binder)
            service = remote
            if (remote != null) waiting.connected(remote)
            else waiting.failed(AssociationAttempt.NeedsVerification("Shizuku API user service unavailable"))
            notifyChanged()
        }

        override fun onServiceDisconnected(name: ComponentName) = serviceDisconnected("Shizuku API user service disconnected")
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

    fun associate(
        userId: Int, address: String, trace: DiagnosticOperation, canPrepare: () -> Boolean,
        tryDispatch: () -> Boolean, callback: (AssociationAttempt) -> Unit,
    ) {
        if (!ready()) {
            callback(AssociationAttempt.Unavailable)
            return
        }
        fun completed(result: AssociationAttempt) {
            if (!closed) callback(result)
            notifyChanged()
        }
        fun submit(remote: IAssociationService) {
            executor.execute {
                if (closed) return@execute
                if (!tryDispatch()) {
                    main.post {
                        if (closed) return@post
                        // A real operation may have joined while the worker was giving up its turn.
                        if (canPrepare()) submit(remote) else completed(AssociationAttempt.Interrupted)
                    }
                    return@execute
                }
                val diagnostic = try {
                    remote.associate(userId, address).orEmpty().also { trace.event("association.shizuku_call_returned") }
                } catch (error: Exception) {
                    trace.failure("association.shizuku_call_failed", error)
                    error.toString()
                } catch (error: LinkageError) {
                    trace.failure("association.shizuku_call_failed", error)
                    error.toString()
                }
                main.post { completed(AssociationAttempt.NeedsVerification(diagnostic)) }
            }
        }
        fun connected(remote: IAssociationService) {
            // Binding can complete after the originating page has lost eligibility.
            if (canPrepare()) submit(remote) else completed(AssociationAttempt.Interrupted)
        }
        val remote = service?.takeIf { it.asBinder().isBinderAlive }
        if (remote != null) {
            connected(remote)
        } else {
            val alreadyBinding = binding != null
            // A superseded preparation can give its turn to another request without rebinding.
            binding = Binding(::connected, callback)
            if (!alreadyBinding) try {
                main.postDelayed(bindingTimeout, 5_000)
                Shizuku.bindUserService(args, connection)
            } catch (error: RuntimeException) {
                serviceDisconnected(error.toString())
            }
        }
    }

    private fun takeBinding(): Binding? = binding.also {
        binding = null
        main.removeCallbacks(bindingTimeout)
    }

    private fun serviceDisconnected(diagnostic: String) {
        service = null
        if (!closed) takeBinding()?.failed?.invoke(AssociationAttempt.NeedsVerification(diagnostic))
        notifyChanged()
    }

    fun releaseService(bindingResult: AssociationAttempt = AssociationAttempt.Interrupted) {
        val waiting = takeBinding()
        service = null
        try {
            if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, connection, true)
        } catch (_: RuntimeException) {
        }
        // A task handed to the worker settles there, even if unbinding makes the call fail.
        if (!closed) waiting?.failed?.invoke(bindingResult)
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
