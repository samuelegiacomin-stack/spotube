/* Copyright (C) 2026 Spotube Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.spotube.spotube.core.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

@Composable
internal actual fun rememberSwipeThresholdFeedback(): (deep: Boolean) -> Unit {
    val feedback = LocalHapticFeedback.current
    return remember(feedback) {
        { deep -> feedback.performHapticFeedback(
            if (deep) HapticFeedbackType.LongPress else HapticFeedbackType.SegmentTick,
        ) }
    }
}
