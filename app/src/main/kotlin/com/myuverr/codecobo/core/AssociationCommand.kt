// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

object AssociationCommand {
    private val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun arguments(userId: Int, packageName: String?, address: String?): List<String> {
        val normalized = normalizeBluetoothAddress(address)
        require(userId >= 0 && packageName != null && packageNamePattern.matches(packageName) && normalized != null) {
            "Invalid association arguments"
        }
        return java.util.List.of("cmd", "companiondevice", "associate", userId.toString(), packageName, normalized)
    }
}
