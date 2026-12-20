// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import java.util.concurrent.TimeUnit

@Entity(tableName = "events", indices = [Index("wallMillis")])
internal data class DiagnosticEvent(
    val wallMillis: Long,
    val elapsedMillis: Long,
    val process: String,
    val operation: String?,
    val device: String?,
    val source: String,
    val name: String,
    val fields: String,
    @PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    // Field values are restricted to ASCII; this includes an allowance for row metadata.
    val eventBytes: Int = 96 + process.length + (operation?.length ?: 0) + (device?.length ?: 0) +
        source.length + name.length + fields.length,
)

@Entity(tableName = "journal_state")
internal data class JournalState(
    @PrimaryKey val id: Int = 1,
    val bytes: Long = 0,
    val expired: Long = 0,
    val capacityRemoved: Long = 0,
    @Embedded val losses: JournalLosses = JournalLosses(),
)

internal data class JournalLosses(
    val queueDropped: Long = 0,
    val captureFailed: Long = 0,
    val writeFailed: Long = 0,
    val deviceMissing: Long = 0,
) {
    operator fun plus(other: JournalLosses) = JournalLosses(
        queueDropped + other.queueDropped, captureFailed + other.captureFailed,
        writeFailed + other.writeFailed, deviceMissing + other.deviceMissing,
    )
}

internal data class JournalRemoval(val count: Long, val bytes: Long)
internal data class JournalOldest(val sequence: Long, val eventBytes: Int)

@Dao
internal abstract class DiagnosticDao {
    @Insert abstract fun insert(event: DiagnosticEvent)
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract fun putState(state: JournalState)
    @Query("SELECT * FROM journal_state WHERE id = 1") abstract fun state(): JournalState?
    @Query("SELECT * FROM events WHERE sequence > :after ORDER BY sequence LIMIT :limit")
    abstract fun page(after: Long, limit: Int): List<DiagnosticEvent>
    @Query("SELECT COUNT(*) AS count, COALESCE(SUM(eventBytes), 0) AS bytes FROM events WHERE wallMillis < :cutoff")
    abstract fun expired(cutoff: Long): JournalRemoval
    @Query("DELETE FROM events WHERE wallMillis < :cutoff") abstract fun deleteExpired(cutoff: Long)
    @Query("SELECT sequence, eventBytes FROM events ORDER BY sequence LIMIT 16") abstract fun oldest(): List<JournalOldest>
    @Query("DELETE FROM events WHERE sequence <= :last") abstract fun deleteThrough(last: Long)
    @Query("DELETE FROM events") abstract fun deleteEvents()

    @Transaction
    open fun initialize() {
        if (state() == null) putState(JournalState())
    }

    @Transaction
    open fun append(event: DiagnosticEvent, anchor: DiagnosticEvent?, now: Long, limit: Long, losses: JournalLosses) {
        val state = requireNotNull(state())
        if (anchor != null) insert(anchor)
        insert(event)
        val added = event.eventBytes + (anchor?.eventBytes ?: 0)
        putState(trim(state.copy(bytes = state.bytes + added, losses = state.losses + losses), now, limit))
    }

    @Transaction
    open fun retained(now: Long, losses: JournalLosses): JournalState {
        val state = requireNotNull(state())
        val kept = trim(state, now, DiagnosticJournal.MAX_BYTES).let {
            if (losses == JournalLosses()) it else it.copy(losses = it.losses + losses)
        }
        if (kept !== state) putState(kept)
        return kept
    }

    private fun trim(state: JournalState, now: Long, limit: Long): JournalState {
        val cutoff = now - TimeUnit.DAYS.toMillis(DiagnosticJournal.MAX_AGE_DAYS)
        val age = expired(cutoff)
        if (age.count != 0L) deleteExpired(cutoff)
        var bytes = state.bytes - age.bytes
        var removed = 0L
        while (bytes > limit) {
            val prefix = oldest()
            var through = prefix.first().sequence
            for (row in prefix) {
                bytes -= row.eventBytes
                removed++
                through = row.sequence
                if (bytes <= limit) break
            }
            deleteThrough(through)
        }
        return if (age.count == 0L && removed == 0L) state else state.copy(
            bytes = bytes, expired = state.expired + age.count, capacityRemoved = state.capacityRemoved + removed,
        )
    }

    @Transaction
    open fun clear() {
        deleteEvents()
        putState(JournalState())
    }
}

@Database(entities = [DiagnosticEvent::class, JournalState::class], version = 2)
internal abstract class DiagnosticDatabase : RoomDatabase() {
    abstract fun events(): DiagnosticDao
}
