// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.management

import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*

/** Coalesces refreshes; closing cancels publication, not an in-flight Binder call. */
internal class ManagementLoader(private val reader: ManagementReader) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var requested = false
    var data by mutableStateOf(ManagementData(loading = true))
        private set

    fun refresh() {
        if (!scope.isActive) return
        requested = true
        if (job?.isActive == true) return
        job = scope.launch {
            do {
                requested = false
                val result = try {
                    withContext(Dispatchers.IO) { reader.read() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: RuntimeException) {
                    unavailable(error)
                } catch (error: PackageManager.NameNotFoundException) {
                    unavailable(error)
                }
                ensureActive()
                data = result
            } while (requested)
        }
    }

    private fun unavailable(error: Exception) = data.copy(loading = false, associationError = error.javaClass.simpleName)

    override fun close() = scope.cancel()
}
