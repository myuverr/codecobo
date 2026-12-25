// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Confirmed user choice, independent of the service's current availability. */
internal class ShizukuSelection(context: Context) {
    private val preferences = context.getSharedPreferences("mode", Context.MODE_PRIVATE)

    /** The app's main-thread mode change invalidates a dispatch receipt before touching preferences. */
    val dispatchRevision: Any? get() = stableRevision

    var requested: Boolean
        get() = preferences.getBoolean(Key, false)
        set(value) {
            stableRevision = null
            try {
                preferences.edit { putBoolean(Key, value) }
            } finally {
                stableRevision = Any()
            }
        }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        @Volatile private var stableRevision: Any? = Any()
        const val Key = "shizuku"
    }
}
