// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.management

data class OwnAssociation(val id: Int, val address: String?, val name: String?)

data class ManagementData(
    val associations: List<OwnAssociation> = emptyList(),
    val associationError: String? = null,
    val batteryExempt: Boolean? = null,
    val diagnostics: String = "",
    val version: String = "",
    val loading: Boolean = false,
    val readError: String? = null,
)
