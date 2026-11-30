// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import android.content.res.Resources
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.presentation.AudioText

internal fun homePendingSummary(state: HomeState, resources: Resources, names: Map<CodecId, String>): String? {
    val intent = state.submission
    val parts = buildList {
        if (intent?.applies == true) {
            val request = checkNotNull(state.request)
            val actual = checkNotNull(state.actual)
            val audio = AudioText(resources)
            if (request.id.key != actual.id?.key) {
                val name = names[request.id] ?: CodecNames.fallback(resources, request.id)
                add(resources.getString(R.string.notice_pending_codec, name))
            }
            if (request.sampleRate != actual.sampleRate)
                add(resources.getString(R.string.notice_pending_rate, audio.rate(request.sampleRate)))
            if (request.bitsPerSample != 0 && request.bitsPerSample != actual.bitsPerSample)
                add(resources.getString(R.string.notice_pending_bits, audio.bitsLabel(request.bitsPerSample)))
            request.ldacPolicy?.takeUnless { it == actual.ldacPolicy }?.let {
                add(resources.getString(R.string.notice_pending_quality, audio.policyLabel(it)))
            }
            request.lhdcQuality?.takeUnless { it.matches(actual.lhdcQuality) }?.let {
                add(audio.lhdcLabel(it.codec, it.level))
            }
            if (request.channelMode != 0 && request.channelMode != actual.channelMode)
                add(resources.getString(R.string.notice_pending_channel, audio.channelLabel(request.channelMode)))
        }
        when (intent?.profile) {
            ProfileUpdate.SAVE_TARGET -> {
                if (state.saved?.enabled != true)
                    add(resources.getString(R.string.notice_pending_restore_enable))
                else if (isEmpty())
                    add(resources.getString(R.string.notice_pending_save_current))
            }
            ProfileUpdate.DISABLE_RESTORE -> add(resources.getString(R.string.notice_pending_restore_disable))
            else -> Unit
        }
    }
    val pending = parts.takeIf { it.isNotEmpty() }
        ?.joinToString(resources.getString(R.string.audio_field_separator))
        ?.let { resources.getString(R.string.notice_pending_changes, it) }
    val paused = if (state.restorePaused) resources.getString(R.string.notice_restore_paused) else null
    return if (pending != null && paused != null) resources.getString(R.string.notice_summary_with_pause, pending, paused)
        else pending ?: paused
}
