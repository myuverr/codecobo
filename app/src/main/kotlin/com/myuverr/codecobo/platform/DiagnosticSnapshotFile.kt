// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** One FIFO command writes this file; only that export can read it, after the command returns. */
internal class DiagnosticSnapshotFile private constructor(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val rawOutput: FileOutputStream,
) : Closeable {
    fun write(event: DiagnosticEvent) {
        output.writeLong(event.sequence)
        output.writeLong(event.wallMillis)
        output.writeLong(event.elapsedMillis)
        output.writeUTF(event.process)
        output.writeUTF(event.operation.orEmpty())
        output.writeUTF(event.device.orEmpty())
        output.writeUTF(event.source)
        output.writeUTF(event.name)
        output.writeUTF(event.fields)
    }

    fun flush() = output.flush()

    fun events(count: Int): Sequence<DiagnosticEvent> = sequence {
        repeat(count) {
            val sequence = input.readLong()
            yield(DiagnosticEvent(
                wallMillis = input.readLong(), elapsedMillis = input.readLong(), process = input.readUTF(),
                operation = input.readUTF().ifEmpty { null }, device = input.readUTF().ifEmpty { null },
                source = input.readUTF(), name = input.readUTF(), fields = input.readUTF(), sequence = sequence,
            ))
        }
    }.constrainOnce()

    override fun close() {
        // If a waiter gives up, close the descriptor without flushing the actor's buffer.
        try { rawOutput.close() } finally { input.close() }
    }

    companion object {
        fun open(cacheDir: File): DiagnosticSnapshotFile {
            val path = File.createTempFile("diagnostic-snapshot-", ".tmp", cacheDir)
            try {
                val input = DataInputStream(FileInputStream(path).buffered())
                try {
                    val output = FileOutputStream(path)
                    try {
                        // Android/Linux keeps the open descriptors usable. Even process death leaves
                        // no snapshot containing log data behind; unlink before admitting any rows.
                        if (!path.delete()) throw IOException("Cannot unlink diagnostic snapshot")
                        return DiagnosticSnapshotFile(input, DataOutputStream(output.buffered()), output)
                    } catch (failure: Throwable) {
                        runCatching { output.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                        throw failure
                    }
                } catch (failure: Throwable) {
                    runCatching { input.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                    throw failure
                }
            } finally {
                if (path.exists()) path.delete()
            }
        }
    }
}
