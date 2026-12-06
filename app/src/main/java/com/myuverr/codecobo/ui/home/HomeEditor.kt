// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcProbeGroup
import com.myuverr.codecobo.core.LhdcQuality
import com.myuverr.codecobo.core.LhdcProbeReport
import java.io.Serializable

/** The draft keeps explicit choices only; resolving a target never mutates it. */
internal data class HomeEditor(
    val deviceAddress: String? = null,
    val codecId: CodecId? = null,
    val sampleRate: Int? = null,
    val bitsPerSample: Int? = null,
    val channelMode: Int? = null,
    val ldacPolicy: LdacQuality? = null,
    val lhdcLevel: Int? = null,
) : Serializable {
    fun resolve(
        actual: CodecState?, capabilities: List<CodecCapability>, lastKnown: Boolean = false,
        probeReport: LhdcProbeReport? = null,
    ): ParameterValues = ParameterValues(this, actual, capability(actual, capabilities), capabilities, lastKnown, probeReport)

    private fun capability(actual: CodecState?, capabilities: List<CodecCapability>): CodecCapability? {
        val key = (codecId ?: actual?.id)?.key ?: return null
        val rows = capabilities.filter { it.id.key == key }
        val first = rows.firstOrNull() ?: return null
        // The union is for the options UI, not proof that an individual combination is supported.
        return rows.drop(1).fold(first) { merged, row ->
            merged.copy(
                sampleRateMask = merged.sampleRateMask or row.sampleRateMask,
                bitsPerSampleMask = merged.bitsPerSampleMask or row.bitsPerSampleMask,
                channelModeMask = merged.channelModeMask or row.channelModeMask,
            )
        }
    }
}

internal typealias ParameterEdit = (ParameterValues, HomeEditor) -> HomeEditor

internal fun <T : Any> parameterEdit(field: (ParameterValues) -> ParameterValue<T>, value: T): ParameterEdit =
    { parameters, editor -> field(parameters).select(editor, value) }

internal enum class LhdcFilterStatus { UNFILTERED, FILTERED, NEEDS_RETEST }

internal class ParameterValues(
    editor: HomeEditor,
    actual: CodecState?,
    private val capability: CodecCapability?,
    private val capabilities: List<CodecCapability>,
    private val lastKnown: Boolean,
    probeReport: LhdcProbeReport?,
) {
    val codecId get() = capability?.id
    val lhdcCodec = capability?.lhdcBitrateCodec
    private val sameCodec = codecId?.key?.let { it == actual?.id?.key } == true

    private val fields = mutableListOf<ParameterValue<*>>()

    val sampleRate = parameter(AudioParameters.rates(capability?.sampleRateMask ?: 0),
        editor.sampleRate, actual?.sampleRate, unspecified = 0) { copy(sampleRate = it) }
    val bitsPerSample = parameter(AudioParameters.bits(capability?.bitsPerSampleMask ?: 0),
        editor.bitsPerSample, actual?.bitsPerSample, unspecified = 0) { copy(bitsPerSample = it) }
    val channelMode = parameter(AudioParameters.channels(capability?.channelModeMask ?: 0),
        editor.channelMode, actual?.channelMode, unspecified = 0) { copy(channelMode = it) }
    val ldacPolicy = parameter(capability?.ldacPolicies.orEmpty(), editor.ldacPolicy, actual?.ldacPolicy) {
        copy(ldacPolicy = it)
    }
    private val audioTarget = codecId?.let { id ->
        sampleRate.target?.let { CodecRequest(id, it, bitsPerSample.target ?: 0, channelMode.target ?: 0) }
    }
    // A request may omit bit depth or channel mode, but a probe group must match one complete capability row.
    private val probeGroup = audioTarget?.takeIf {
        lhdcCodec != null && it.bitsPerSample != 0 && it.channelMode != 0 && CodecRules.valid(it, capabilities)
    }?.let { LhdcProbeGroup(it.id.key, it.sampleRate, it.bitsPerSample, it.channelMode) }

    private val protocolLevels = capability?.lhdcLevels.orEmpty()
    private val filteredLevels = if (probeGroup != null && lhdcCodec != null)
        probeReport?.confirmedLevels(probeGroup, lhdcCodec) else null
    val lhdcLevel = parameter(protocolLevels, editor.lhdcLevel, actual?.lhdcQuality?.level,
        available = filteredLevels ?: protocolLevels) { copy(lhdcLevel = it) }

    val lhdcFilterStatus = when {
        probeReport == null -> LhdcFilterStatus.UNFILTERED
        probeReport.needsRetest -> LhdcFilterStatus.NEEDS_RETEST
        probeGroup != null && lhdcCodec != null && !probeReport.hasGroup(probeGroup, lhdcCodec) ->
            LhdcFilterStatus.UNFILTERED
        else -> LhdcFilterStatus.FILTERED
    }
    val submissionProbeSource = probeReport?.revision?.takeIf { filteredLevels != null && lhdcLevel.selected != null }

    val hasAudioIntent = editor.codecId != null || fields.any { it.hasEdit }

    private fun <T : Any> parameter(
        options: List<T>,
        explicit: T?,
        actual: T?,
        unspecified: T? = null,
        available: List<T> = options,
        replace: HomeEditor.(T) -> HomeEditor,
    ): ParameterValue<T> = ParameterValue(options, available, explicit, actual, sameCodec, lastKnown, unspecified, replace)
        .also(fields::add)

    fun request(): CodecRequest? {
        val target = audioTarget ?: return null
        if (fields.any { it.unavailable }) return null
        return target.copy(
            ldacPolicy = ldacPolicy.target,
            lhdcQuality = lhdcCodec?.let { codec -> lhdcLevel.target?.let { LhdcQuality(codec, it) } },
        ).takeIf { CodecRules.valid(it, capabilities) }
    }
}

internal class ParameterValue<T : Any>(
    supported: List<T>,
    val options: List<T>,
    explicit: T?,
    actual: T?,
    sameCodec: Boolean,
    lastKnown: Boolean,
    unspecified: T?,
    private val replace: HomeEditor.(T) -> HomeEditor,
) {
    val observed = actual.takeIf { sameCodec && !lastKnown && it != unspecified }
    val hasEdit = supported.isNotEmpty() && explicit != null && explicit != unspecified

    // A restriction can remove an implicit default, but must never replace an explicit preference.
    val target = when {
        supported.isEmpty() -> null
        explicit != null -> explicit
        sameCodec -> actual
        else -> actual?.takeIf { it in supported } ?: supported.first()
    }.takeUnless { it == unspecified || (explicit == null && options != supported && it !in options) }

    val selected get() = target?.takeIf { it in options }
    val unavailable get() = target != null && selected == null

    fun select(editor: HomeEditor, value: T): HomeEditor =
        if (value in options) editor.replace(value) else editor
}
