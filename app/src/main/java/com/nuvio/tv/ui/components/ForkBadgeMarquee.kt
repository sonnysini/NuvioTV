package com.nuvio.tv.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// Fork: the badge row scrolls when it is wider than the card. Upstream used
// basicMarquee, which never started on the stream cards (the row stopped
// after a few badges and the rest stayed hidden). This measures the row
// without a width limit and slides it left and back while [active].

private const val ForkMarqueeStartDelayMs = 1200L
private const val ForkMarqueeEndPauseMs = 1500L

@Composable
internal fun Modifier.forkBadgeMarquee(active: Boolean): Modifier {
    var overflow by remember { mutableIntStateOf(0) }
    val offset = remember { Animatable(0f) }
    val pxPerSecond = with(LocalDensity.current) { 45.dp.toPx() }
    LaunchedEffect(active, overflow) {
        offset.snapTo(0f)
        if (!active || overflow <= 0) return@LaunchedEffect
        val durationMs = (overflow / pxPerSecond * 1000f).toInt().coerceAtLeast(300)
        while (true) {
            delay(ForkMarqueeStartDelayMs)
            offset.animateTo(-overflow.toFloat(), tween(durationMs, easing = LinearEasing))
            delay(ForkMarqueeEndPauseMs)
            offset.animateTo(0f, tween(durationMs, easing = LinearEasing))
        }
    }
    return this
        .clipToBounds()
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity))
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width
            val newOverflow = (placeable.width - width).coerceAtLeast(0)
            if (newOverflow != overflow) overflow = newOverflow
            layout(width, placeable.height) {
                placeable.placeRelativeWithLayer(0, 0) { translationX = offset.value }
            }
        }
}
