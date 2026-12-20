// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcQuality
import com.myuverr.codecobo.core.ManualSubmission
import com.myuverr.codecobo.core.RestoreEngine
import com.myuverr.codecobo.presentation.lhdcBitrateKbps
import java.util.concurrent.TimeUnit.NANOSECONDS

/** Never serializes names, platform objects, exception messages or raw command output. */
internal class DiagnosticFields {
    private val fields = linkedMapOf<String, Any?>()

    fun number(name: String, value: Int?) = number(name, value?.toLong())
    fun number(name: String, value: Long?) = add(name, value)
    fun flag(name: String, value: Boolean?) = add(name, value)
    fun choice(name: String, value: Enum<*>?) = add(name, value?.takeIf { safeCode(it.name) })
    fun reference(name: String, id: String?) = add(name, id?.takeIf(::isDiagnosticId)?.let(::DiagnosticReference))

    // Only app codes and documented build/protocol identifiers, never arbitrary external text.
    fun code(name: String, value: String?) = add(name, value?.takeIf(::safeCode))

    private fun add(name: String, value: Any?) {
        if (!fieldName.matches(name) || name in reserved || fields.containsKey(name)) return
        fields[name] = value
    }

    fun values(): Map<String, Any?> = fields

    fun encode(): String = buildString {
        for ((name, value) in fields) {
            val item = when (value) {
                null -> "u"
                is Long -> "n$value"
                is Boolean -> if (value) "b1" else "b0"
                is String -> "c$value"
                is Enum<*> -> "c${value.name}"
                is DiagnosticReference -> "r${value.id}"
                else -> error("Unexpected diagnostic field type")
            }
            // Reserve space for the marker. Never store a partial field or skip ahead to later fields.
            val separator = if (isEmpty()) 0 else 1
            if (length + separator + name.length + 1 + item.length + 1 + truncated.length > MAX_FIELD_BYTES) {
                if (isNotEmpty()) append(' ')
                append(truncated)
                break
            }
            if (isNotEmpty()) append(' ')
            append(name).append('=').append(item)
        }
    }

    fun candidate(candidate: RestoreCandidate) {
        choice("eligibility", candidate.eligibility)
        number("session", candidate.session)
        number("revision", candidate.revision)
    }

    fun target(request: CodecRequest) {
        codec("target", request.id, request.sampleRate, request.bitsPerSample, request.channelMode)
        request.ldacPolicy?.let { choice("target_ldac", it) }
        request.lhdcQuality?.takeIf { LhdcCodec.canBe(request.id, it.codec) }?.let {
            choice("target_lhdc", it.codec)
            lhdcQuality("target", it, it.tag?.takeIf(it.codec::validTag))
        }
    }

    fun actual(state: CodecState?) = observedCodec("actual", state)

    private fun observedCodec(prefix: String, state: CodecState?) {
        if (state == null) {
            code(prefix, "unavailable")
            return
        }
        codec(prefix, state.id, state.sampleRate, state.bitsPerSample, state.channelMode)
        if (LdacQuality.supports(state.id)) {
            val policy = state.ldacPolicy?.name ?: "DEFAULT".takeIf { LdacQuality.isDefault(state) }
            code("${prefix}_ldac", policy)
        }
        state.lhdc?.let {
            choice("${prefix}_lhdc", it)
            if (it.supportsBitrate) lhdcQuality(prefix, state.lhdcQuality, state.lhdcTag,
                unspecified = LhdcCodec.isUnspecified(state.specific.one))
        }
    }

    fun manualExecution(result: ManualSubmission.Result) {
        val outcome = result.outcome
        choice("path", result.path)
        choice("status", outcome.status)
        choice("issue", outcome.issue)
        number("verification_stages", outcome.stages.size)
        actual(outcome.actual)
        if (outcome.stageOutput != outcome.actual) observedCodec("stage_output", outcome.stageOutput)
        outcome.stageError?.let(::failure)
    }

    private fun lhdcQuality(prefix: String, quality: LhdcQuality?, tag: Long?, unspecified: Boolean = false) {
        number("${prefix}_lhdc_level", quality?.level)
        number("${prefix}_lhdc_tag", tag)
        val valid = quality?.takeIf { it.codec.accepts(it.level) }
        val bitrate = valid?.let { lhdcBitrateKbps(it.codec, it.level) }
        code("${prefix}_lhdc_mode", when {
            bitrate != null -> "fixed"
            valid != null -> "adaptive"
            unspecified -> "unspecified"
            else -> null
        })
        if (bitrate != null) number("${prefix}_lhdc_nominal_kbps", bitrate)
    }

    private fun codec(prefix: String, id: CodecId?, rate: Int, depth: Int, channels: Int) {
        code("${prefix}_codec_type", when (id) {
            is CodecId.Legacy -> "legacy"
            is CodecId.Extended -> "extended"
            null -> null
        })
        number("${prefix}_codec_id", id?.rawValue)
        number("${prefix}_rate_mask", rate)
        number("${prefix}_depth_mask", depth)
        number("${prefix}_channel_mask", channels)
    }

    fun restoreResult(result: RestoreEngine.Result) {
        choice("status", result.status)
        choice("reason", result.reason)
        actual(result.actual)
        result.stageError?.let(::failure)
    }

    fun verification(evidence: ApplyEngine.Verification) {
        choice("status", evidence.status)
        actual(evidence.actual)
        choice("observed_via", evidence.source)
        number("output_offset_ms", evidence.outputOffsetNanos?.let(NANOSECONDS::toMillis))
        choice("last_direct_read", evidence.lastDirectRead)
        number("direct_reads", evidence.reads)
        number("usable_reads", evidence.usableReads)
        number("codec_reports", evidence.reports)
        number("distinct_outputs", evidence.distinct)
        number("selected_changes", (evidence.outputObservations - 1).coerceAtLeast(0))
        number("duration_ms", NANOSECONDS.toMillis(evidence.durationNanos))
        evidence.lastReadFailure?.let { code("last_read_exception", it.javaClass.name) }
    }

    fun failure(error: Throwable) {
        code("exception", error.javaClass.name)
        error.stackTrace.asSequence()
            .filter { it.className.startsWith("com.myuverr.codecobo.") }
            .take(3)
            .forEachIndexed { index, frame ->
                code("app_frame_${index + 1}", "${frame.className}.${frame.methodName}:${frame.lineNumber}")
            }
    }

    companion object {
        private const val MAX_FIELD_BYTES = 1536
        private const val truncationField = "fields_truncated"
        private const val truncated = "$truncationField=b1"
        private val envelope = setOf("seq", "time", "elapsed_ms", "process", "op", "device", "source", "event")
        private val reserved = envelope + truncationField
        private val token = Regex("[A-Za-z0-9_.:$<>-]{1,240}")
        private val addressLike = Regex("(?i)(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}")
        private val fieldName = Regex("[a-z][a-z0-9_]{0,79}")

        private fun safeCode(value: String) = token.matches(value) && !addressLike.containsMatchIn(value) && !isDiagnosticId(value)

        // The leading marker describes the producer's type, never the field name or the value's appearance.
        fun decode(encoded: String): Map<String, Any?> = buildMap {
            for (item in encoded.splitToSequence(' ')) {
                val end = item.indexOf('=')
                if (end <= 0 || end == item.lastIndex) continue
                val name = item.substring(0, end)
                if (containsKey(name) || name in envelope || !fieldName.matches(name)) continue
                if (name == truncationField && item != truncated) continue
                val body = item.substring(end + 2)
                val value = when (item[end + 1]) {
                    'u' -> if (body.isEmpty()) null else continue
                    'n' -> body.toLongOrNull() ?: continue
                    'b' -> when (body) { "0" -> false; "1" -> true; else -> continue }
                    'c' -> body.takeIf(::safeCode) ?: continue
                    'r' -> body.takeIf(::isDiagnosticId)?.let(::DiagnosticReference) ?: continue
                    else -> continue
                }
                put(name, value)
            }
        }
    }
}

@JvmInline
internal value class DiagnosticReference(val id: String)

internal inline fun diagnosticFields(facts: DiagnosticFields.() -> Unit): DiagnosticFields = DiagnosticFields().apply(facts)
