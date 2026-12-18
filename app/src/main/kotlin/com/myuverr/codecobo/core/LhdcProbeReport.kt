// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

internal enum class ProbePublication { PUBLISHED, SKIPPED, NOT_CURRENT }

internal data class LhdcReportRevision(val address: String, val completedAtMillis: Long)

internal data class LhdcProbeReport(
    val revision: LhdcReportRevision,
    val needsRetest: Boolean,
    val entries: List<LhdcProbeEntry>,
) {
    private val groups = entries.groupBy { it.target.group to it.target.version }
        .mapValues { (_, groupEntries) -> groupEntries.associateBy { it.target.level } }

    /** The group was in the probe plan, even if none of its levels could be covered. */
    fun hasGroup(group: LhdcProbeGroup, version: LhdcCodec): Boolean = (group to version) in groups

    /** Null falls back to protocol options; an empty list means every level was conclusively rejected. */
    fun confirmedLevels(group: LhdcProbeGroup, version: LhdcCodec): List<Int>? {
        val byLevel = groups[group to version] ?: return null
        val levels = version.levels
        if (levels.any { byLevel[it]?.covered != true }) return null
        val confirmed = levels.filter { byLevel[it]?.status == LhdcProbeStatus.CONFIRMED }
        return confirmed.takeIf {
            it.isNotEmpty() || levels.all { level -> byLevel[level]?.status == LhdcProbeStatus.NOT_ACHIEVED }
        }
    }
}
