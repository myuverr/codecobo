// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.util.Locale

private val bluetoothAddressPattern = Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")

internal fun normalizeBluetoothAddress(value: String?): String? =
    value?.takeIf(bluetoothAddressPattern::matches)?.uppercase(Locale.ROOT)
