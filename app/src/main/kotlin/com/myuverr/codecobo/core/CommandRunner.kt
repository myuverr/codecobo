// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs fixed argv commands with bounded output. */
object CommandRunner {
    data class Result(val exitCode: Int, val timedOut: Boolean, val output: String)

    fun run(arguments: List<String>, timeoutMillis: Long): Result {
        val process = ProcessBuilder(arguments).redirectErrorStream(true).start()
        val captured = ByteArrayOutputStream()
        val reader = Thread({
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        synchronized(captured) {
                            val keep = minOf(count, 8192 - captured.size())
                            if (keep > 0) captured.write(buffer, 0, keep)
                        }
                    }
                }
            } catch (_: IOException) {
                // Process timeout closes its stream.
            }
        }, "association-output")
        reader.isDaemon = true
        reader.start()
        try {
            val finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                process.waitFor(500, TimeUnit.MILLISECONDS)
            }
            reader.join(1000)
            val output = synchronized(captured) { captured.toString(Charsets.UTF_8.name()) }
            return Result(if (finished) process.exitValue() else -1, !finished, output)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
            process.outputStream.close()
            process.errorStream.close()
        }
    }
}
