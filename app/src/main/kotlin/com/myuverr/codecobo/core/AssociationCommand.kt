// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.Locale

object AssociationCommand {
    private val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val addressPattern = Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")

    fun arguments(userId: Int, packageName: String?, address: String?): List<String> {
        require(userId >= 0 && packageName != null && packageNamePattern.matches(packageName)
            && address != null && addressPattern.matches(address)) {
            "Invalid association arguments"
        }
        return java.util.List.of(
            "cmd", "companiondevice", "associate", userId.toString(), packageName, address.uppercase(Locale.ROOT),
        )
    }
}
