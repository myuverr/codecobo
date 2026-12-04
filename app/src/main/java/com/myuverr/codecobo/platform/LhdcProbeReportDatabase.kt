// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import androidx.room.*
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcProbeEntry
import com.myuverr.codecobo.core.LhdcProbeGroup
import com.myuverr.codecobo.core.LhdcProbeReport
import com.myuverr.codecobo.core.LhdcProbeScan
import com.myuverr.codecobo.core.LhdcProbeStatus
import com.myuverr.codecobo.core.LhdcProbeTarget
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.core.ProbePublication

@Entity(tableName = "reports")
internal data class LhdcProbeReportDevice(
    @PrimaryKey val address: String,
    val completedAtMillis: Long,
    val needsRetest: Boolean = false,
)

@Entity(
    tableName = "report_entries",
    primaryKeys = ["address", "extended", "codecId", "sampleRate", "bitsPerSample", "channelMode", "version", "level"],
    foreignKeys = [ForeignKey(
        entity = LhdcProbeReportDevice::class, parentColumns = ["address"], childColumns = ["address"],
        onDelete = ForeignKey.CASCADE,
    )],
)
internal data class StoredLhdcProbeEntry(
    val address: String,
    val extended: Boolean,
    val codecId: Long,
    val sampleRate: Int,
    val bitsPerSample: Int,
    val channelMode: Int,
    val version: LhdcCodec,
    val level: Int,
    val status: LhdcProbeStatus,
    val covered: Boolean,
) {
    fun entry(): LhdcProbeEntry {
        val id = if (extended) CodecId.Extended(codecId) else CodecId.Legacy(codecId.toInt())
        val group = LhdcProbeGroup(id, sampleRate, bitsPerSample, channelMode)
        return LhdcProbeEntry(LhdcProbeTarget(group, version, level), status, covered)
    }

    companion object {
        fun from(address: String, entry: LhdcProbeEntry): StoredLhdcProbeEntry {
            val (group, version, level) = entry.target
            return StoredLhdcProbeEntry(address, group.id is CodecId.Extended, group.id.rawValue, group.sampleRate,
                group.bitsPerSample, group.channelMode, version, level, entry.status, entry.covered)
        }
    }
}

/** Synchronous report operations must run off the UI thread. */
@Dao
internal abstract class LhdcProbeReportStore {
    @Query("SELECT * FROM reports WHERE address = :address")
    protected abstract fun device(address: String): LhdcProbeReportDevice?

    @Query("""
        SELECT * FROM report_entries WHERE address = :address
        ORDER BY extended, codecId, sampleRate, bitsPerSample, channelMode, version, level
    """)
    protected abstract fun entries(address: String): List<StoredLhdcProbeEntry>

    @Query("DELETE FROM reports WHERE address = :address")
    abstract fun clear(address: String)
    @Query("UPDATE reports SET needsRetest = 1 WHERE address = :address AND completedAtMillis = :completedAtMillis")
    protected abstract fun flagNeedsRetest(address: String, completedAtMillis: Long): Int
    @Insert protected abstract fun insert(device: LhdcProbeReportDevice)
    @Insert protected abstract fun insert(entries: List<StoredLhdcProbeEntry>)

    fun markNeedsRetest(revision: LhdcReportRevision): Boolean =
        flagNeedsRetest(revision.address, revision.completedAtMillis) != 0

    @Transaction
    open fun find(address: String): LhdcProbeReport? {
        val report = device(address) ?: return null
        return LhdcProbeReport(
            LhdcReportRevision(address, report.completedAtMillis), report.needsRetest,
            entries(address).map(StoredLhdcProbeEntry::entry),
        )
    }

    /**
     * [beginPublication] checks cancellation and lease ownership inside the transaction before any mutation.
     * Once admitted, let the transaction finish without interruption; it is not atomic with Bluetooth state.
     */
    @Transaction
    open fun publish(
        address: String,
        completedAtMillis: Long,
        scan: LhdcProbeScan,
        beginPublication: () -> Boolean,
    ): ProbePublication {
        if (!scan.canPublish(hasPrevious = device(address) != null)) return ProbePublication.SKIPPED
        val report = LhdcProbeReportDevice(address, completedAtMillis)
        val entries = scan.entries.map { StoredLhdcProbeEntry.from(address, it) }
        if (!beginPublication()) return ProbePublication.NOT_CURRENT
        clear(address)
        insert(report)
        insert(entries)
        return ProbePublication.PUBLISHED
    }

    companion object {
        private var store: LhdcProbeReportStore? = null

        @Synchronized
        fun get(context: Context): LhdcProbeReportStore = store ?: Room.databaseBuilder(
            context.applicationContext, LhdcProbeReportDatabase::class.java, "lhdc-probe-reports.db",
        ).build().reports().also { store = it }
    }
}

@Database(
    entities = [LhdcProbeReportDevice::class, StoredLhdcProbeEntry::class],
    version = 1,
)
internal abstract class LhdcProbeReportDatabase : RoomDatabase() {
    abstract fun reports(): LhdcProbeReportStore
}
