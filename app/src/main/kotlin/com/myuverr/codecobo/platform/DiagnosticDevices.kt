// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** A non-exportable Android Keystore key is never stored alongside the tags in Room. */
internal class DiagnosticDevices(secret: SecretKey) {
    private val digest = Mac.getInstance(ALGORITHM).apply { init(secret) }
    private val scope = encode(digest.doFinal("codecobo-diagnostic-device-key".toByteArray(Charsets.US_ASCII)))

    // A journal writer or one report owns each instance. Only tags, not these addresses, leave memory.
    fun key(address: String?): String? {
        val normalized = usableAddress(address) ?: return null
        return "$scope/${encode(digest.doFinal(normalized.toByteArray(Charsets.US_ASCII)))}"
    }

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(16))

    companion object {
        private const val ALIAS = "codecobo.diagnostic.devices"
        private const val ALGORITHM = "HmacSHA256"
        private const val KEYSTORE = "AndroidKeyStore"
        private val placeholders = setOf("00:00:00:00:00:00", "02:00:00:00:00:00")
        val tags = DiagnosticDeviceTags(::open)

        fun usableAddress(address: String?): String? = normalizeBluetoothAddress(address)?.takeUnless { it in placeholders }

        // Only the identity worker opens or uses the key.
        private fun open(): DiagnosticDevices? = try {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            val key = if (store.containsAlias(ALIAS)) store.getKey(ALIAS, null) as? SecretKey
            else KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, KEYSTORE).apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_SHA256).build())
            }.generateKey()
            key?.let(::DiagnosticDevices)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: ProviderException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}

/** Misses warm a bounded cache, never delay a journal command or amend an already written row. */
internal class DiagnosticDeviceTags(private val open: () -> DiagnosticDevices?) {
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        { task -> Thread(task, "diagnostic-device-key").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }
    private val pending = mutableSetOf<String>()
    private val cached = LinkedHashMap<String, String>(64, 0.75f, true)
    private var devices: DiagnosticDevices? = null // worker only
    private var retryAt = 0L

    @Synchronized
    fun find(address: String?): String? {
        val known = DiagnosticDevices.usableAddress(address) ?: return null
        cached[known]?.let { return it }
        if (backingOff() || !pending.add(known)) return null
        try {
            worker.execute { prepare(known) }
        } catch (_: RejectedExecutionException) {
            pending.remove(known)
        }
        return null
    }

    /** A single export batch uses the same bounded worker as cache warmups and never waits under its lock. */
    suspend fun forExport(addresses: Set<String>, timeoutMillis: Long = 250): Map<String, String> {
        val resolved = ConcurrentHashMap<String, String>()
        val missing = addresses.filter { address ->
            val cachedTag = synchronized(this) { cached[address] }
            if (cachedTag != null) resolved[address] = cachedTag
            cachedTag == null
        }
        if (missing.isEmpty()) return resolved.toMap()

        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val finished = CompletableDeferred<Unit>()
        val request = Runnable {
            try {
                for (address in missing) {
                    if (!finished.isActive || System.nanoTime() - deadline >= 0) break
                    val tag = loadTag(address)
                    if (tag != null && finished.isActive && System.nanoTime() - deadline < 0) resolved[address] = tag
                }
            } finally {
                finished.complete(Unit)
            }
        }
        try {
            worker.execute(request)
        } catch (_: RejectedExecutionException) {
            return resolved.toMap()
        }
        try {
            withTimeoutOrNull(timeoutMillis) { finished.await() }
        } finally {
            // Do not interrupt a Keystore call. Skip the rest of an abandoned or expired batch.
            finished.cancel()
            worker.remove(request)
        }
        return resolved.toMap()
    }

    private fun backingOff() = retryAt != 0L && System.nanoTime() - retryAt < 0

    private fun prepare(address: String) {
        try {
            loadTag(address)
        } finally {
            synchronized(this) { pending.remove(address) }
        }
    }

    private fun loadTag(address: String): String? {
        synchronized(this) {
            cached[address]?.let { return it }
            if (backingOff()) return null
        }
        val tag = try {
            val instance = devices ?: open().also { devices = it }
            instance?.key(address)
        } catch (_: ProviderException) {
            devices = null
            null
        } catch (_: SecurityException) {
            devices = null
            null
        }
        synchronized(this) {
            if (tag == null) {
                retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            } else {
                val previousScope = cached.values.firstOrNull()?.substringBefore('/')
                if (previousScope != null && previousScope != tag.substringBefore('/')) cached.clear()
                if (cached.size == 64) cached.remove(cached.keys.first())
                cached[address] = tag
            }
        }
        return tag
    }
}
