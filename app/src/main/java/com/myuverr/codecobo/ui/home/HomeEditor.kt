// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.core.AudioParameters
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcQuality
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
    fun resolve(actual: CodecState?, capabilities: List<CodecCapability>, lastKnown: Boolean = false): ParameterValues =
        ParameterValues(this, actual, capability(actual, capabilities), capabilities, lastKnown)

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

internal class ParameterValues(
    editor: HomeEditor,
    actual: CodecState?,
    private val capability: CodecCapability?,
    private val capabilities: List<CodecCapability>,
    private val lastKnown: Boolean,
) {
    val codecId get() = capability?.id
    val lhdcCodec get() = capability?.lhdcBitrateCodec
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
    val lhdcLevel = parameter(capability?.lhdcLevels.orEmpty(), editor.lhdcLevel, actual?.lhdcQuality?.level) {
        copy(lhdcLevel = it)
    }

    val hasAudioIntent = editor.codecId != null || fields.any { it.hasEdit }

    private fun <T : Any> parameter(
        options: List<T>,
        explicit: T?,
        actual: T?,
        unspecified: T? = null,
        replace: HomeEditor.(T) -> HomeEditor,
    ): ParameterValue<T> = ParameterValue(options, explicit, actual, sameCodec, lastKnown, unspecified, replace)
        .also(fields::add)

    fun request(): CodecRequest? {
        val id = codecId ?: return null
        val rate = sampleRate.target ?: return null
        if (fields.any { it.unavailable }) return null
        return CodecRequest(
            id, rate, bitsPerSample.target ?: 0, channelMode.target ?: 0,
            ldacPolicy = ldacPolicy.target,
            lhdcQuality = lhdcCodec?.let { codec -> lhdcLevel.target?.let { LhdcQuality(codec, it) } },
        ).takeIf { CodecRules.valid(it, capabilities) }
    }
}

internal class ParameterValue<T : Any>(
    val options: List<T>,
    explicit: T?,
    actual: T?,
    sameCodec: Boolean,
    lastKnown: Boolean,
    unspecified: T?,
    private val replace: HomeEditor.(T) -> HomeEditor,
) {
    val observed = actual.takeIf { sameCodec && !lastKnown && it != unspecified }
    val hasEdit = options.isNotEmpty() && explicit != null && explicit != unspecified

    // An unavailable preference stays the target; replacing it with a default would lose intent.
    val target = when {
        options.isEmpty() -> null
        explicit != null -> explicit
        sameCodec -> actual
        else -> actual?.takeIf { it in options } ?: options.first()
    }.takeUnless { it == unspecified }

    val selected get() = target?.takeIf { it in options }
    val unavailable get() = target != null && selected == null

    fun select(editor: HomeEditor, value: T): HomeEditor =
        if (value in options) editor.replace(value) else editor
}
