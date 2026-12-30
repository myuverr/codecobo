// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.SubmissionIntent.TargetIntent
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcProbeGroup
import com.myuverr.codecobo.core.LhdcQuality
import com.myuverr.codecobo.core.LhdcProbeReport
import com.myuverr.codecobo.core.specifiedBitDepth
import com.myuverr.codecobo.core.specifiedChannelMode
import java.io.Serializable

/** The editor stores explicit choices in the serialized [HomeDraft]; resolving a target never mutates it. */
internal data class HomeEditor(
    val deviceAddress: String? = null,
    val codecId: CodecId? = null,
    val sampleRate: Int? = null,
    val bitsPerSample: Int? = null,
    val channelMode: Int? = null,
    val ldacPolicy: LdacQuality? = null,
    val lhdcLevel: Int? = null,
    val implicitParameterCodec: CodecId? = null,
    /** The codec carrying the retained level, even while its bitrate protocol is temporarily unknown. */
    val lhdcLevelCodec: CodecId? = null,
    // A selection may name a target for saving without granting permission to change the output.
    val audioChanges: Set<Choice> = emptySet(),
) : Serializable {
    enum class Choice { CODEC, RATE, DEPTH, CHANNEL, LDAC, LHDC }

    fun authorize(choice: Choice, change: Boolean) =
        copy(audioChanges = if (change) audioChanges + choice else audioChanges - choice)

    val hasParameterEdits get() = sampleRate != null || (bitsPerSample ?: 0) != 0 ||
        (channelMode ?: 0) != 0 || ldacPolicy != null || lhdcLevel != null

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

internal fun HomeEditor.withLhdcLevel(level: Int?, codec: CodecId?) =
    copy(lhdcLevel = level, lhdcLevelCodec = codec?.key.takeIf { level != null })

internal typealias ParameterEdit = (ParameterValues, HomeEditor) -> HomeEditor

internal fun <T : Any> parameterEdit(field: (ParameterValues) -> ParameterValue<T>, value: T): ParameterEdit =
    { parameters, editor -> field(parameters).select(editor, value) }

internal fun discardParameter(field: (ParameterValues) -> ParameterValue<*>): ParameterEdit =
    { parameters, editor -> field(parameters).discard(editor) }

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
    private val implicitCodecChanged = editor.implicitParameterCodec?.let { it.key != actual?.id?.key } == true

    private val fields = mutableListOf<ParameterValue<*>>()

    val sampleRate = parameter(HomeEditor.Choice.RATE, AudioParameters.rates(capability?.sampleRateMask ?: 0),
        editor.sampleRate, actual?.sampleRate, unspecified = 0) { copy(sampleRate = it) }
    val bitsPerSample = parameter(HomeEditor.Choice.DEPTH, AudioParameters.bits(capability?.bitsPerSampleMask ?: 0),
        editor.bitsPerSample, actual?.bitsPerSample, unspecified = 0) { copy(bitsPerSample = it) }
    val channelMode = parameter(HomeEditor.Choice.CHANNEL, AudioParameters.channels(capability?.channelModeMask ?: 0),
        editor.channelMode, actual?.channelMode, unspecified = 0) { copy(channelMode = it) }
    private val ldacOptions = capability?.ldacPolicies.orEmpty()
    val ldacPolicy = parameter(HomeEditor.Choice.LDAC, ldacOptions, editor.ldacPolicy.takeIf { ldacOptions.isNotEmpty() }, actual?.ldacPolicy) {
        copy(ldacPolicy = it)
    }
    private val audioTarget = codecId?.let { id ->
        sampleRate.target?.let { CodecRequest(id, it, bitsPerSample.target ?: 0, channelMode.target ?: 0) }
    }
    // A request may omit bit depth or channel mode, but a probe group must match one complete capability row.
    private val probeGroup = audioTarget?.let {
        val depth = it.specifiedBitDepth ?: return@let null
        val channel = it.specifiedChannelMode ?: return@let null
        if (lhdcCodec != null && CodecRules.valid(it, capabilities))
            LhdcProbeGroup(it.id.key, it.sampleRate, depth, channel)
        else null
    }

    private val protocolLevels = capability?.lhdcLevels.orEmpty()
    private val filteredLevels = if (probeGroup != null && lhdcCodec != null)
        probeReport?.confirmedLevels(probeGroup, lhdcCodec) else null
    val lhdcLevel = parameter(HomeEditor.Choice.LHDC, protocolLevels,
        editor.lhdcLevel.takeIf { lhdcCodec != null || editor.lhdcLevelCodec == (editor.codecId ?: actual?.id)?.key },
        actual?.lhdcQuality?.level, available = filteredLevels ?: protocolLevels) {
        withLhdcLevel(it, capability?.id)
    }

    val lhdcFilterStatus = when {
        probeReport == null -> LhdcFilterStatus.UNFILTERED
        probeReport.needsRetest -> LhdcFilterStatus.NEEDS_RETEST
        probeGroup != null && lhdcCodec != null && !probeReport.hasGroup(probeGroup, lhdcCodec) ->
            LhdcFilterStatus.UNFILTERED
        else -> LhdcFilterStatus.FILTERED
    }
    val submissionProbeSource = probeReport?.revision?.takeIf { filteredLevels != null && lhdcLevel.selected != null }

    val targetIntent = when {
        editor.codecId != null && HomeEditor.Choice.CODEC in editor.audioChanges ||
            fields.any { it.hasEdit && it.choice in editor.audioChanges } -> TargetIntent.CHANGE_OUTPUT
        editor.codecId != null || fields.any { it.hasEdit } -> TargetIntent.SAVE_SELECTED
        else -> TargetIntent.FOLLOW_OUTPUT
    }

    private fun <T : Any> parameter(
        choice: HomeEditor.Choice,
        options: List<T>,
        explicit: T?,
        actual: T?,
        unspecified: T? = null,
        available: List<T> = options,
        replace: HomeEditor.(T?) -> HomeEditor,
    ): ParameterValue<T> = ParameterValue(choice, options, available, explicit, actual, sameCodec, lastKnown, unspecified, replace)
        .also(fields::add)

    fun request(): CodecRequest? {
        val target = audioTarget ?: return null
        if (implicitCodecChanged || fields.any { it.unavailable }) return null
        return target.copy(
            ldacPolicy = ldacPolicy.target,
            lhdcQuality = lhdcCodec?.let { codec -> lhdcLevel.target?.let { LhdcQuality(codec, it) } },
        ).takeIf { CodecRules.valid(it, capabilities) }
    }
}

internal class ParameterValue<T : Any>(
    val choice: HomeEditor.Choice,
    supported: List<T>,
    val options: List<T>,
    explicit: T?,
    actual: T?,
    sameCodec: Boolean,
    lastKnown: Boolean,
    unspecified: T?,
    private val replace: HomeEditor.(T?) -> HomeEditor,
) {
    val observed = actual.takeIf { sameCodec && !lastKnown && it != unspecified }
    val hasEdit = explicit != null && explicit != unspecified

    // Missing options can remove an implicit default, but must not turn an explicit audio value into a wildcard.
    val target = when {
        explicit != null -> explicit
        supported.isEmpty() -> null
        sameCodec -> actual
        else -> actual?.takeIf { it in supported } ?: supported.first()
    }.takeUnless { it == unspecified || (explicit == null && options != supported && it !in options) }

    val selected get() = target?.takeIf { it in options }
    val unavailable get() = target != null && selected == null
    val canDiscard get() = hasEdit && options.isEmpty()

    fun select(editor: HomeEditor, value: T): HomeEditor =
        if (value in options) editor.replace(value).authorize(choice, value != observed) else editor

    fun discard(editor: HomeEditor): HomeEditor =
        if (canDiscard) editor.replace(null).authorize(choice, false) else editor
}
