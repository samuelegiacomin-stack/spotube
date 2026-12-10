/* Copyright (C) 2026 Spotube Contributors. SPDX-License-Identifier: AGPL-3.0-or-later */
package org.spotube.spotube.core.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** iOS supplies reachability even while metadata plugins are loading. */
object DeviceConnectivity {
    private val onlineState = MutableStateFlow(true)
    val online = onlineState.asStateFlow()

    fun setOnline(online: Boolean) {
        onlineState.value = online
    }
}
