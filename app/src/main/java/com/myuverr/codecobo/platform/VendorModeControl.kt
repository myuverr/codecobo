// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.OppProtocol
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Applies a device-side vendor switch.
 *
 * Hi-Res is addressed through the vendor GATT channel the companion app uses. The system low-latency
 * switch cannot be reached from an app yet, so that mode records the choice and exports the state a
 * before/after comparison needs to identify the mechanism.
 */
class VendorModeControl(context: Context) {
    data class Outcome(val ok: Boolean, val lines: List<String>)

    /** What the app already knows about the current output; only used for the exported snapshot. */
    data class Observation(val actual: CodecState?, val capabilities: List<CodecCapability>)

    /** Writes the low-latency configuration; the platform layer owns the A2DP write. */
    fun interface LowLatencyWriter {
        @Throws(Exception::class)
        fun write(enabled: Boolean, restore: CodecState?): CodecState?
    }

    private val app = context.applicationContext
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter

    fun apply(
        address: String, mode: VendorMode, enabled: Boolean, observation: Observation? = null,
        lowLatency: LowLatencyWriter? = null,
    ): Outcome = when (mode) {
        VendorMode.HI_RES -> OppEarbudControl(app).setHiRes(address, enabled).let {
            Outcome(it.ok, it.lines)
        }
        VendorMode.LOW_LATENCY -> lowLatencyOutcome(address, enabled, observation, lowLatency)
    }

    /**
     * The system switch works by writing the LHDC low-latency codec configuration, so this writes the
     * same configuration directly. The configuration it replaces is kept so the switch can undo it.
     */
    private fun lowLatencyOutcome(
        address: String, enabled: Boolean, observation: Observation?, writer: LowLatencyWriter?,
    ): Outcome {
        val exported = lowLatencyLines(address, enabled, observation)
        if (writer == null) return Outcome(false, listOf("low_latency failed: no_writer") + exported)
        val store = VendorModeStore(app)
        return try {
            val restore = if (enabled) null else store.latencyRestore(address)
            val previous = writer.write(enabled, restore)
            if (enabled) store.setLatencyRestore(address, previous)
            Outcome(true, listOf("low_latency enabled=$enabled had_restore=${restore != null} replaced=" +
                (previous?.let { "rate=${it.sampleRate} bits=${it.bitsPerSample} specific=" + it.specific.one + "/" +
                    it.specific.two + "/" + it.specific.three + "/" + it.specific.four } ?: "none")) + exported)
        } catch (error: Exception) {
            Outcome(false, listOf("low_latency failed: " + error) + exported)
        }
    }

    /** Cheap state lines without any binder calls, so a broadcast can capture them safely. */
    fun stateLines(actual: CodecState?, capabilities: List<CodecCapability>): List<String> {
        if (actual == null) return listOf("actual=unavailable")
        return buildList {
            add("summary rate=" + actual.sampleRate + " bits=" + actual.bitsPerSample +
                " channel=" + actual.channelMode + " specific=" + actual.specific.one + "/" +
                actual.specific.two + "/" + actual.specific.three + "/" + actual.specific.four)
            add("actual id=" + actual.id?.rawValue + " name=" + actual.systemName)
            for (capability in capabilities) {
                add("capability id=" + capability.id.rawValue + " name=" + capability.systemName +
                    " rates=" + capability.sampleRateMask + " bits=" + capability.bitsPerSampleMask +
                    " channels=" + capability.channelModeMask)
            }
        }
    }

    private fun lowLatencyLines(address: String, enabled: Boolean, observation: Observation?): List<String> = buildList {
        add("low_latency requested=$enabled mechanism=unconfirmed")
        add("The system switch is not reachable from an app yet; this records the choice and exports state.")
        addAll(observationLines(observation))
        addAll(audioLines())
        addAll(metadataLines(address))
        addAll(settingsLines())
    }

    /**
     * The audio path parameters a vendor stack tunes without touching the codec configuration. Each
     * parameter gets its own line because the log truncates a single one.
     */
    private fun audioLines(): List<String> = buildList {
        val audio = try {
            app.getSystemService(AudioManager::class.java)
        } catch (_: RuntimeException) {
            null
        }
        if (audio == null) {
            add("audio=unavailable")
            return@buildList
        }
        try {
            add("audio frames_per_buffer=" + audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
            add("audio sample_rate=" + audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE))
        } catch (error: RuntimeException) {
            add("audio property_failed exception=" + error.javaClass.simpleName)
        }
        try {
            val parameters = audio.getParameters("")
            if (parameters.isNullOrBlank()) {
                add("audio parameters=empty")
            } else {
                for (piece in parameters.split(';')) {
                    if (piece.isNotBlank()) add("audio param=" + piece.take(MAX_VALUE))
                }
            }
        } catch (error: RuntimeException) {
            add("audio parameters_failed exception=" + error.javaClass.simpleName)
        }
    }

    /** One line per state group keeps a before/after comparison readable. */
    private fun observationLines(observation: Observation?): List<String> {
        val actual = observation?.actual ?: return listOf("actual=unavailable")
        return stateLines(actual, observation.capabilities)
    }

    /**
     * Per-device vendor state usually lives in the metadata the Bluetooth stack keeps, which has no
     * public reader but is worth exporting while the mechanism is unknown.
     */
    private fun metadataLines(address: String): List<String> {
        val device = try {
            adapter?.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return listOf("metadata=unavailable")
        return (0..METADATA_KEYS).map { key ->
            val value = try {
                HiddenApiBypass.invoke(BluetoothDevice::class.java, device, "getMetadata", key) as? ByteArray
            } catch (_: ReflectiveOperationException) {
                null
            } catch (_: RuntimeException) {
                null
            } catch (_: LinkageError) {
                null
            }
            "metadata $key=" + (value?.let { OppProtocol.hex(it) } ?: "null")
        }
    }

    private fun settingsLines(): List<String> = buildList {
        for (uri in listOf(Settings.System.CONTENT_URI, Settings.Secure.CONTENT_URI, Settings.Global.CONTENT_URI)) {
            val namespace = uri.lastPathSegment ?: uri.toString()
            try {
                app.contentResolver.query(uri, arrayOf(NAME, VALUE), null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(NAME)
                    val valueIndex = cursor.getColumnIndex(VALUE)
                    while (cursor.moveToNext()) {
                        val name = if (nameIndex >= 0) cursor.getString(nameIndex) else continue
                        if (!KEY_PATTERN.containsMatchIn(name)) continue
                        val value = if (valueIndex >= 0) cursor.getString(valueIndex).orEmpty() else ""
                        add("$namespace $name=${value.take(MAX_VALUE)}")
                    }
                } ?: add("$namespace read_unavailable")
            } catch (error: RuntimeException) {
                add("$namespace read_failed exception=" + error.javaClass.simpleName)
            }
        }
        // Sorted so two dumps can be compared line by line.
        sort()
    }

    private companion object {
        const val NAME = "name"
        const val VALUE = "value"
        const val MAX_VALUE = 120
        const val METADATA_KEYS = 31
        val KEY_PATTERN = Regex("(?i)blue|bt_|_bt|a2dp|latency|lhdc|ldac|codec")
    }
}
