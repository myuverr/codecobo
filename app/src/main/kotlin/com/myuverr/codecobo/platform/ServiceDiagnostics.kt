// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.app.ActivityManager
import android.app.Service

/** Records current process state and the latest exit reason. */
internal object ServiceDiagnostics {
    fun record(service: Service, source: String, stage: String) {
        try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            val detail = buildString {
                append("type=${service.foregroundServiceType} importance=${info.importance}")
                val previous = service.getSystemService(ActivityManager::class.java)
                    ?.getHistoricalProcessExitReasons(service.packageName, 0, 1)
                    ?.firstOrNull()
                if (previous != null) {
                    append(" previousExitReason=${previous.reason} previousExitTime=${previous.timestamp}")
                }
            }
            RestoreTrace.event(service, "", source, stage, detail)
        } catch (error: RuntimeException) {
            RestoreTrace.failure(service, "", source, "process.sample_failed", error)
        } catch (error: LinkageError) {
            RestoreTrace.failure(service, "", source, "process.sample_failed", error)
        }
    }
}
