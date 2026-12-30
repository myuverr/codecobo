// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.platform.ProfileFacts
import java.io.Serializable

/** For incompatible changes to the serialized draft (including nested types), update [HomeViewModel.SavedDraftViewModelKey]. */
internal data class HomeDraft(
    val editor: HomeEditor = HomeEditor(),
    val restore: RestoreDraft? = null,
    val pendingSaved: SavedDraft? = null,
) : Serializable {
    fun reconcile(screen: ScreenState, facts: ProfileFacts?, editorInvalidated: Boolean): HomeDraft {
        val address = screen.selectedAddress
        val restoreOverride = restore?.takeIf {
            it.address == address && (facts == null || it.enabled != (facts.profile(address)?.enabled == true))
        }
        val pending = pendingSaved?.takeIf { it.address == address }
        val capabilities = screen.snapshot?.capabilities.orEmpty()
        return when {
            pending == null || capabilities.isEmpty() -> {
                val reset = editorInvalidated || editor.deviceAddress != address
                val preferences = if (reset) HomeEditor(deviceAddress = address) else editor
                HomeDraft(preferences, restoreOverride, pending)
            }
            CodecRules.valid(pending.request, capabilities) -> HomeDraft(pending.target, restoreOverride)
            else -> HomeDraft(HomeEditor(deviceAddress = address), restoreOverride, pending)
        }
    }
}

internal data class RestoreDraft(val address: String, val enabled: Boolean) : Serializable

internal data class SavedDraft(val address: String, val request: CodecRequest) : Serializable {
    // This target comes only from the user's Edit action in the device library.
    val target get() = HomeEditor(address, request.id, request.sampleRate,
        request.bitsPerSample, request.channelMode, request.ldacPolicy, audioChanges = HomeEditor.Choice.entries.toSet())
        .withLhdcLevel(request.lhdcQuality?.level, request.id)
}
