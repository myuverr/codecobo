// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.os.Build
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import org.lsposed.hiddenapibypass.HiddenApiBypass

// The native index is needed to address a selectable row, not to identify an extended codec.
@Suppress("DEPRECATION")
internal object A2dpCodecs {
    data class Candidate(val capability: CodecCapability, val config: BluetoothCodecConfig)

    private fun BluetoothCodecConfig.id(): CodecId? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            extendedCodecType?.let { CodecId.Extended(it.codecId) }
        } else CodecId.legacyOrNull(codecType)

    private fun systemName(config: BluetoothCodecConfig, id: CodecId): String? = try {
        when (id) {
            is CodecId.Legacy -> HiddenApiBypass.invoke(
                BluetoothCodecConfig::class.java, null, "getCodecName", id.type,
            ) as? String
            is CodecId.Extended -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                config.extendedCodecType?.codecName
            } else null
        }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    } catch (_: LinkageError) {
        null
    }

    fun state(config: BluetoothCodecConfig, includeSystemName: Boolean = true): CodecState = with(config) {
        val id = id()
        CodecState(id, sampleRate, bitsPerSample, channelMode,
            CodecSpecific(codecSpecific1, codecSpecific2, codecSpecific3, codecSpecific4),
            if (includeSystemName) id?.let { systemName(this, it) } else null)
    }

    fun candidates(status: BluetoothCodecStatus): List<Candidate> {
        val rows = status.codecsSelectableCapabilities.orEmpty().mapNotNull { config ->
            if (CodecId.legacyOrNull(config.codecType) == null) return@mapNotNull null
            val id = config.id() ?: return@mapNotNull null
            Candidate(CodecCapability(id, config.sampleRate, config.bitsPerSample, config.channelMode,
                systemName(config, id)), config)
        }
        val ambiguous = rows.groupBy { it.capability.id.key }.filterValues { group ->
            group.any { it.config.codecType != group.first().config.codecType }
        }.keys
        return rows.filterNot { it.capability.id.key in ambiguous }
    }

    fun preference(request: CodecRequest, actual: CodecState?, candidates: List<Candidate>): BluetoothCodecConfig? {
        val matching = candidates.firstOrNull { it.capability.supports(request) }
        require(matching != null && CodecRules.sane(request)) {
            "Device capabilities changed; select again after the state updates"
        }
        val old = actual?.takeIf { it.id?.key == request.id.key }
        val inherited = request.copy(
            bitsPerSample = if (request.bitsPerSample == 0) old?.bitsPerSample ?: 0 else request.bitsPerSample,
            channelMode = if (request.channelMode == 0) old?.channelMode ?: 0 else request.channelMode,
        )
        // Inherited optional values must not turn a supported request into an unsupported combination.
        val preferred = inherited.takeIf { candidates.any { row -> row.capability.supports(it) } } ?: request
        val base = old?.specific ?: CodecSpecific()
        val specific = when {
            request.lhdcQuality != null -> request.lhdcQuality.applyTo(base) ?: return null
            request.ldacPolicy != null -> request.ldacPolicy.applyTo(base)
            else -> base
        }
        return BluetoothCodecConfig.Builder().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                setExtendedCodecType(checkNotNull(matching.config.extendedCodecType))
            } else {
                setCodecType(matching.config.codecType)
            }
            setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
            setSampleRate(request.sampleRate)
            setBitsPerSample(preferred.bitsPerSample)
            setChannelMode(preferred.channelMode)
            setCodecSpecific1(specific.one)
            setCodecSpecific2(specific.two)
            setCodecSpecific3(specific.three)
            setCodecSpecific4(specific.four)
        }.build()
    }
}
