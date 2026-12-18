// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Confirmed user choice, independent of the service's current availability. */
internal class ShizukuSelection(context: Context) {
    private val preferences = context.getSharedPreferences("mode", Context.MODE_PRIVATE)

    var requested: Boolean
        get() = preferences.getBoolean(Key, false)
        set(value) { preferences.edit { putBoolean(Key, value) } }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        const val Key = "shizuku"
    }
}
