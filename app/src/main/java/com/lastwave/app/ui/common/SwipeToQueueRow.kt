package com.lastwave.app.ui.common

import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.QueuePlayNext
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Wraps a vertical track row so swiping right triggers [onPlayNext] and swiping left
 * triggers [onAddToQueue], then springs back without dismissing the row.
 *
 * Uses [detectHorizontalDragGestures] + [Animatable] instead of Material3's
 * SwipeToDismissBox so horizontal swipes inside MainShell's HorizontalPager
 * are claimed by the track row rather than switching tabs.
 */
@Composable
fun SwipeToQueueRow(
    trackTitle: String,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(14.dp),
    onPlayNext: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (onPlayNext == null && onAddToQueue == null) {
        Box(modifier = modifier) { content() }
        return
    }
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val latestPlayNext by rememberUpdatedState(onPlayNext)
    val latestAddToQueue by rememberUpdatedState(onAddToQueue)
    val latestTitle by rememberUpdatedState(trackTitle)

    val thresholdPx = with(density) { 64.dp.toPx() }
    val maxDragPx = with(density) { 128.dp.toPx() }
    val offsetX = remember { Animatable(0f) }
    var thresholdHapticPlayed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(shape)
            .pointerInput(onPlayNext != null, onAddToQueue != null) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        thresholdHapticPlayed = false
                    },
                    onDragCancel = {
                        thresholdHapticPlayed = false
                        scope.launch {
                            offsetX.animateTo(
                                0f,
                                spring(stiffness = Spring.StiffnessMediumLow),
                            )
                        }
                    },
                    onDragEnd = {
                        val current = offsetX.value
                        if (current >= thresholdPx && latestPlayNext != null) {
                            if (!thresholdHapticPlayed) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            latestPlayNext?.invoke()
                            Toast.makeText(context, "Playing next: $latestTitle", Toast.LENGTH_SHORT).show()
                        } else if (current <= -thresholdPx && latestAddToQueue != null) {
                            if (!thresholdHapticPlayed) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                            latestAddToQueue?.invoke()
                            Toast.makeText(context, "Added to queue: $latestTitle", Toast.LENGTH_SHORT).show()
                        }
                        thresholdHapticPlayed = false
                        scope.launch {
                            offsetX.animateTo(
                                0f,
                                spring(stiffness = Spring.StiffnessMediumLow),
                            )
                        }
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        val minX = if (latestAddToQueue != null) -maxDragPx else 0f
                        val maxX = if (latestPlayNext != null) maxDragPx else 0f
                        val next = (offsetX.value + dragAmount).coerceIn(minX, maxX)
                        if (next != offsetX.value || dragAmount != 0f) {
                            change.consume()
                        }
                        if (!thresholdHapticPlayed &&
                            ((next >= thresholdPx && latestPlayNext != null) ||
                                (next <= -thresholdPx && latestAddToQueue != null))
                        ) {
                            thresholdHapticPlayed = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        } else if (thresholdHapticPlayed && next > -thresholdPx && next < thresholdPx) {
                            thresholdHapticPlayed = false
                        }
                        scope.launch { offsetX.snapTo(next) }
                    },
                )
            },
    ) {
        val currentOffset = offsetX.value
        if (currentOffset != 0f) {
            val isPlayNext = currentOffset > 0f
            val bgColor = if (isPlayNext) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            }
            val fgColor = if (isPlayNext) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            }
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(bgColor)
                    .padding(horizontal = 20.dp),
                contentAlignment = if (isPlayNext) Alignment.CenterStart else Alignment.CenterEnd,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isPlayNext) {
                        Icon(
                            imageVector = Icons.Filled.QueuePlayNext,
                            contentDescription = "Play Next",
                            tint = fgColor,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = "Play Next",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = fgColor,
                        )
                    } else {
                        Text(
                            text = "Add to Queue",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = fgColor,
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                            contentDescription = "Add to Queue",
                            tint = fgColor,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
        Box(
            modifier = Modifier.graphicsLayer { translationX = offsetX.value },
        ) {
            content()
        }
    }
}
