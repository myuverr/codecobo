// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.os.Binder
import com.myuverr.codecobo.core.AssociationCommand
import com.myuverr.codecobo.core.CommandRunner

/** Shizuku user service, not an Android Service component. */
class AssociationUserService : IAssociationService.Stub {
    private val ownerUid: Int
    private val packageName: String?

    constructor() {
        ownerUid = -1
        packageName = ""
    }

    constructor(context: Context) {
        ownerUid = context.applicationInfo.uid
        packageName = context.packageName
    }

    private fun enforceOwner(userId: Int) {
        if (ownerUid < 0 || Binder.getCallingUid() != ownerUid || userId != ownerUid / 100_000) {
            throw SecurityException("Only the owning app and user may request this operation")
        }
    }

    override fun associate(userId: Int, address: String?): String {
        enforceOwner(userId)
        return try {
            val result = CommandRunner.run(AssociationCommand.arguments(userId, packageName, address), 5_000)
            val status = if (result.timedOut) "Command timed out" else "Command exit code: ${result.exitCode}"
            "$status\n${result.output}"
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            "Association interrupted"
        } catch (error: Exception) {
            error.toString()
        }
    }

    override fun destroy() {
        System.exit(0)
    }
}
