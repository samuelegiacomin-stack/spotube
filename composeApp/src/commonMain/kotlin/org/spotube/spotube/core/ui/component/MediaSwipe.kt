/* Copyright (C) 2026 Kingkor Roy Tirtho and Spotube Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.spotube.spotube.core.ui.component

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.spotube.millennium.composables.MillenniumIcon
import org.spotube.spotube.PlatformType
import org.spotube.spotube.core.ui.theming.AppTheme
import org.spotube.spotube.getPlatform
import org.spotube.spotube.resources.iconsax.Iconsax
import org.spotube.spotube.resources.iconsax.IconsaxAddSquare
import org.spotube.spotube.resources.iconsax.IconsaxHeart
import org.spotube.spotube.resources.iconsax.IconsaxHeart2
import org.spotube.spotube.resources.iconsax.IconsaxMusicPlaylist
import org.spotube.spotube.resources.iconsax.IconsaxNext
import org.spotube.spotube.resources.iconsax.IconsaxPrevious
import spotube.composeapp.generated.resources.Res
import spotube.composeapp.generated.resources.player_add_to_queue_content_description
import spotube.composeapp.generated.resources.track_options_play_next
import spotube.composeapp.generated.resources.track_options_save_as_favorite
import spotube.composeapp.generated.resources.track_options_remove_from_favorites
import spotube.composeapp.generated.resources.playlist_manage_track_membership

@Composable
internal fun QueueSwipeRow(
    onEnqueue: (() -> Unit)?,
    onPlayNext: (() -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    onSaveToPlaylist: (() -> Unit)? = null,
    isFavorite: Boolean = false,
    enabled: Boolean = getPlatform().type == PlatformType.IOS,
    content: @Composable () -> Unit,
) {
    if (onEnqueue == null || !enabled) {
        content()
        return
    }
    val distance = remember { mutableFloatStateOf(0f) }
    val widthFraction = remember { mutableFloatStateOf(0f) }
    val preview = remember { mutableIntStateOf(0) }
    val toRight = widthFraction.floatValue > 0f
    val armed = preview.intValue != 0
    val deep = kotlin.math.abs(preview.intValue) == 2
    val ink = if (armed) AppTheme.colors.onPrimary else AppTheme.colors.onPrimaryContainer
    Box(
        Modifier.fillMaxWidth().clipToBounds()
            .mediaSwipe(distance, widthFraction, onToggleFavorite, onEnqueue, onSaveToPlaylist, onPlayNext,
                preview = preview),
    ) {
        if (kotlin.math.abs(widthFraction.floatValue) > .015f) {
            val icon = when {
                toRight && deep -> Iconsax.IconsaxNext
                toRight -> Iconsax.IconsaxAddSquare
                deep -> Iconsax.IconsaxMusicPlaylist
                isFavorite -> Iconsax.IconsaxHeart2
                else -> Iconsax.IconsaxHeart
            }
            val label = stringResource(when {
                toRight && deep -> Res.string.track_options_play_next
                toRight -> Res.string.player_add_to_queue_content_description
                deep -> Res.string.playlist_manage_track_membership
                isFavorite -> Res.string.track_options_remove_from_favorites
                else -> Res.string.track_options_save_as_favorite
            })
            Box(Modifier.matchParentSize().drawWithContent {
                val reveal = distance.floatValue
                clipRect(left = if (toRight) 0f else size.width + reveal,
                    right = if (toRight) reveal else size.width) { this@drawWithContent.drawContent() }
            }) {
                Row(
                    Modifier.align(if (toRight) Alignment.CenterStart else Alignment.CenterEnd)
                        .padding(horizontal = 8.dp)
                        .graphicsLayer { alpha = if (armed) 1f else .62f }
                        .background(if (armed) AppTheme.colors.primary else AppTheme.colors.primaryContainer, CircleShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (toRight) MillenniumIcon(icon, contentDescription = null, tint = ink,
                        modifier = Modifier.size(19.dp))
                    if (armed) {
                        BasicText(label, style = AppTheme.typography.labelMedium.copy(color = ink),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (!toRight) MillenniumIcon(icon, contentDescription = null, tint = ink,
                        modifier = Modifier.size(19.dp))
                }
            }
        }
        Box(Modifier.graphicsLayer { translationX = distance.floatValue }) { content() }
    }
}

@Composable
internal fun CoverSwipeContent(
    onNext: (() -> Unit)?,
    onPrevious: (() -> Unit)?,
    modifier: Modifier,
    cover: @Composable (Modifier) -> Unit,
) {
    val distance = remember { mutableFloatStateOf(0f) }
    val fraction = remember { mutableFloatStateOf(0f) }
    Box(modifier.mediaSwipe(distance, fraction, onNext, onPrevious, cover = true).clipToBounds()) {
        val delta = fraction.floatValue
        if (delta != 0f) {
            MillenniumIcon(
                if (delta < 0f) Iconsax.IconsaxNext else Iconsax.IconsaxPrevious,
                contentDescription = null,
                tint = AppTheme.colors.primary,
                modifier = Modifier
                    .align(if (delta < 0f) Alignment.CenterEnd else Alignment.CenterStart)
                    .padding(horizontal = 10.dp).size(22.dp)
                    .graphicsLayer { alpha = (kotlin.math.abs(delta) * 3.4f).coerceIn(0f, 1f) },
            )
        }
        cover(Modifier.graphicsLayer {
            translationX = distance.floatValue * .88f
            val motion = kotlin.math.abs(fraction.floatValue).coerceAtMost(.55f)
            scaleX = 1f - motion * .20f
            scaleY = scaleX
        })
    }
}

private const val LongSwipeFraction = .63f

@Composable
private fun Modifier.mediaSwipe(
    distance: MutableFloatState,
    fraction: MutableFloatState,
    onLeft: (() -> Unit)?,
    onRight: (() -> Unit)?,
    onFarLeft: (() -> Unit)? = null,
    onFarRight: (() -> Unit)? = null,
    cover: Boolean = false,
    preview: MutableIntState? = null,
): Modifier {
    val latestLeft by rememberUpdatedState(onLeft)
    val latestRight by rememberUpdatedState(onRight)
    val latestFarLeft by rememberUpdatedState(onFarLeft)
    val latestFarRight by rememberUpdatedState(onFarRight)
    val leftEnabled = onLeft != null
    val rightEnabled = onRight != null
    if (!leftEnabled && !rightEnabled) return this

    val feedback = rememberSwipeThresholdFeedback()
    return pointerInput(leftEnabled, rightEnabled, cover, feedback) {
        coroutineScope {
            var settle: Job? = null
            var drag = 0f
            var armed = 0
            fun update(value: Float) {
                distance.floatValue = value
                fraction.floatValue = value / size.width.coerceAtLeast(1)
            }
            fun level(value: Float): Int = when {
                value >= size.width * LongSwipeFraction && latestFarRight != null -> 2
                value <= -size.width * LongSwipeFraction && latestFarLeft != null -> -2
                value >= maxOf(52.dp.toPx(), size.width * if (cover) .17f else .21f) -> 1
                value <= -maxOf(52.dp.toPx(), size.width * if (cover) .17f else .21f) -> -1
                else -> 0
            }
            fun reset() {
                preview?.intValue = 0
                settle = launch {
                    animate(distance.floatValue, 0f,
                        animationSpec = spring(dampingRatio = .83f, stiffness = Spring.StiffnessMediumLow)
                    ) { value, _ -> update(value) }
                }
            }
            detectHorizontalDragGestures(
                onDragStart = {
                    settle?.cancel()
                    drag = 0f
                    armed = 0
                    preview?.intValue = 0
                    update(0f)
                },
                onHorizontalDrag = { _, dx ->
                    val limit = size.width * if (cover) .53f else .86f
                    drag = (drag + dx).coerceIn(if (leftEnabled) -limit else 0f,
                        if (rightEnabled) limit else 0f)
                    update(drag)
                    val stage = level(drag)
                    preview?.intValue = stage
                    if (stage != 0 && stage != armed) feedback(kotlin.math.abs(stage) == 2)
                    armed = stage
                },
                onDragEnd = {
                    when (armed) {
                        2 -> latestFarRight?.invoke()
                        1 -> latestRight?.invoke()
                        -1 -> latestLeft?.invoke()
                        -2 -> latestFarLeft?.invoke()
                    }
                    reset()
                },
                onDragCancel = { reset() },
            )
        }
    }
}

@Composable
internal expect fun rememberSwipeThresholdFeedback(): (deep: Boolean) -> Unit
