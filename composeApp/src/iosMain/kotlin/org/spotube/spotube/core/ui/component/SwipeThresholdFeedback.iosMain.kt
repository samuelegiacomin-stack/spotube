/* Copyright (C) 2026 Spotube Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.spotube.spotube.core.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UISelectionFeedbackGenerator

@Composable
internal actual fun rememberSwipeThresholdFeedback(): (deep: Boolean) -> Unit = remember {
    val selection = UISelectionFeedbackGenerator()
    val impact = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleMedium)
    val feedback: (Boolean) -> Unit = { deep ->
        if (deep) impact.impactOccurred() else selection.selectionChanged()
    }
    feedback
}
