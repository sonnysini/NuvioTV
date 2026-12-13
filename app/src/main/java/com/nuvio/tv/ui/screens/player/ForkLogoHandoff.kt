package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fork: the title logo flies from the detail page into the loading screen.
 *
 * The detail page keeps the window bounds of its logo; pressing Play arms the hand-off. The next
 * loading screen (stream screen or player) that shows the logo within [ARM_WINDOW_MS] takes those
 * bounds and moves its centred logo from there to its own place, then keeps its usual pulse.
 * With autoplay the stream screen shows its loading screen for a split second before the player:
 * the hand-off is spent only by a flight that finishes, so the player's loading screen gets it.
 */
object ForkLogoHandoff {
    private const val ARM_WINDOW_MS = 4_000L
    private const val FLY_MS = 600

    @Volatile private var bounds: Rect? = null
    @Volatile private var armedAt: Long = 0L
    @Volatile private var flightStartedAt: Long = 0L

    /** Detail page: remembers where its logo is drawn (the logo box, content aligned to the start). */
    fun trackDetailLogo(): Modifier = Modifier.onGloballyPositioned { bounds = it.boundsInWindow() }

    /** Detail page: Play was pressed. */
    fun arm() {
        armedAt = SystemClock.elapsedRealtime()
        flightStartedAt = 0L
    }

    /** Loading screen: the detail logo bounds, if Play was pressed a moment ago and no flight finished since. */
    fun take(): Rect? {
        val at = armedAt
        if (at == 0L || SystemClock.elapsedRealtime() - at > ARM_WINDOW_MS) return null
        return bounds
    }

    private fun spend() {
        armedAt = 0L
    }

    /**
     * Loading screen logo box (content centred): starts drawn over [from] and moves into place.
     * [aspect] is the logo image's width / height, null until the image is loaded.
     */
    @Composable
    fun flyIn(from: Rect?, aspect: Float?): Modifier {
        if (from == null) return Modifier
        var target by remember { mutableStateOf<Rect?>(null) }
        val progress = remember { Animatable(0f) }
        // Hidden until the flight starts: before the image size is known the start box would be wrong.
        var started by remember { mutableStateOf(false) }
        val aspectState = remember { mutableStateOf(aspect) }
        aspectState.value = aspect
        LaunchedEffect(target != null) {
            if (target == null) return@LaunchedEffect
            // Wait a moment for the image size, so start and end match the drawn logo.
            withTimeoutOrNull(300) { snapshotFlow { aspectState.value }.first { it != null } }
            // One flight across loading screens: a later screen picks up where the previous one was.
            val now = SystemClock.elapsedRealtime()
            if (flightStartedAt == 0L) flightStartedAt = now
            val done = ((now - flightStartedAt).toFloat() / FLY_MS).coerceIn(0f, 1f)
            progress.snapTo(done)
            started = true
            val left = ((1f - done) * FLY_MS).toInt()
            if (left > 0) progress.animateTo(1f, tween(left, easing = LinearEasing))
            spend()
        }
        return Modifier
            .onGloballyPositioned { if (target == null) target = it.boundsInWindow() }
            .graphicsLayer {
                val to = target
                if (to == null || !started) {
                    alpha = 0f
                    return@graphicsLayer
                }
                val ratio = aspectState.value ?: (from.width / from.height)
                val start = fit(from, ratio, alignStart = true)
                val end = fit(to, ratio, alignStart = false)
                val t = FastOutSlowInEasing.transform(progress.value)
                val scale = lerp(start.width / end.width, 1f, t)
                transformOrigin = TransformOrigin.Center
                scaleX = scale
                scaleY = scale
                translationX = lerp(start.center.x - end.center.x, 0f, t)
                translationY = lerp(start.center.y - end.center.y, 0f, t)
            }
    }

    /** Where ContentScale.Fit draws an image of [ratio] inside [box]. */
    private fun fit(box: Rect, ratio: Float, alignStart: Boolean): Rect {
        if (box.width <= 0f || box.height <= 0f || ratio <= 0f) return box
        val (w, h) = if (box.width / box.height > ratio) {
            box.height * ratio to box.height
        } else {
            box.width to box.width / ratio
        }
        val left = if (alignStart) box.left else box.center.x - w / 2f
        val top = box.center.y - h / 2f
        return Rect(Offset(left, top), androidx.compose.ui.geometry.Size(w, h))
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
