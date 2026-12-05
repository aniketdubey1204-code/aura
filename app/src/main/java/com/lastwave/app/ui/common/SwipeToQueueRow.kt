package com.lastwave.app.ui.common

import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Wraps a vertical track row so swiping right triggers [onPlayNext] and swiping left
 * triggers [onAddToQueue], then springs back without dismissing the row.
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
    val latestPlayNext by rememberUpdatedState(onPlayNext)
    val latestAddToQueue by rememberUpdatedState(onAddToQueue)
    val latestTitle by rememberUpdatedState(trackTitle)

    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    latestPlayNext?.let { action ->
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        action()
                        Toast.makeText(context, "Playing next: $latestTitle", Toast.LENGTH_SHORT).show()
                    }
                    false
                }
                SwipeToDismissBoxValue.EndToStart -> {
                    latestAddToQueue?.let { action ->
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        action()
                        Toast.makeText(context, "Added to queue: $latestTitle", Toast.LENGTH_SHORT).show()
                    }
                    false
                }
                SwipeToDismissBoxValue.Settled -> false
            }
        },
        positionalThreshold = { totalDistance -> totalDistance * 0.28f },
    )

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = onPlayNext != null,
        enableDismissFromEndToStart = onAddToQueue != null,
        modifier = modifier,
        backgroundContent = {
            val direction = dismissState.dismissDirection
            if (direction != SwipeToDismissBoxValue.Settled) {
                val isPlayNext = direction == SwipeToDismissBoxValue.StartToEnd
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
                        .fillMaxSize()
                        .clip(shape)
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
        },
        content = { content() },
    )
}
