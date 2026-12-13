package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fork: the title logo flies from the detail page into the loading screen.
 *
 * Between the detail page and the player the app shows up to three loading screens (stream
 * screen, then the player's), each fading in with its own logo. Animating inside them made the
 * logo blink and jump. Instead one logo flies on a layer above every screen ([FlightLayer], drawn
 * by the app root): from where the detail page draws it to the centred box where every loading
 * screen draws its logo. While it flies the detail page and the loading screens hide their own
 * logo; once landed it stays while the loading screen's logo fades in underneath, then fades out.
 */
object ForkLogoHandoff {
    private const val FLY_MS = 600
    /** The loading screen's logo fades in 400 + 700 ms after it appears: hand over after that. */
    private const val HOLD_AFTER_PLAY_MS = 1_400L
    private const val FADE_OUT_MS = 300
    private const val IMAGE_WAIT_MS = 250L

    /** Loading screen logo box, centred in the window (LoadingOverlay). */
    private val TargetWidth = 320.dp
    private val TargetHeight = 180.dp

    private class Flight(val from: Rect, val logoUrl: String, val armedAt: Long)

    @Volatile private var detailBounds: Rect? = null
    private var flight by mutableStateOf<Flight?>(null)
    /** True from Play until the flying logo has landed: the screens' own logos stay hidden. */
    private var inFlight by mutableStateOf(false)

    /** Detail page logo: remembers where it is drawn, hidden while its copy flies away. */
    fun trackDetailLogo(): Modifier = Modifier
        .onGloballyPositioned { detailBounds = it.boundsInWindow() }
        .graphicsLayer { alpha = if (inFlight) 0f else 1f }

    /** Detail page: Play was pressed. */
    fun arm(logoUrl: String?) {
        val from = detailBounds ?: return
        if (logoUrl.isNullOrBlank()) return
        flight = Flight(from, logoUrl, SystemClock.elapsedRealtime())
        inFlight = true
    }

    /** Loading screen logo box: hidden while the flying logo has not landed. */
    fun loadingLogo(): Modifier = Modifier.graphicsLayer { alpha = if (inFlight) 0f else 1f }

    /** Drawn once by the app root, above every screen. */
    @Composable
    fun FlightLayer() {
        val current = flight ?: return
        val density = LocalDensity.current
        val progress = remember(current) { Animatable(0f) }
        val layerAlpha = remember(current) { Animatable(0f) }
        var aspect by remember(current) { mutableStateOf<Float?>(null) }
        var window by remember { mutableStateOf<Size?>(null) }

        LaunchedEffect(current) {
            try {
                // The image is in Coil's cache from the detail page: wait a moment for its size.
                withTimeoutOrNull(IMAGE_WAIT_MS) { snapshotFlow { aspect }.first { it != null } }
                layerAlpha.snapTo(1f)
                progress.animateTo(1f, tween(FLY_MS, easing = LinearEasing))
                inFlight = false
                val holdLeft = HOLD_AFTER_PLAY_MS - (SystemClock.elapsedRealtime() - current.armedAt)
                if (holdLeft > 0) delay(holdLeft)
                layerAlpha.animateTo(0f, tween(FADE_OUT_MS))
            } finally {
                if (flight === current) {
                    inFlight = false
                    flight = null
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { window = Size(it.size.width.toFloat(), it.size.height.toFloat()) }
        ) {
            val win = window ?: return@Box
            val boxW = with(density) { TargetWidth.toPx() }
            val boxH = with(density) { TargetHeight.toPx() }
            AsyncImage(
                model = current.logoUrl,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                onSuccess = { success ->
                    val s = success.painter.intrinsicSize
                    if (s.width > 0f && s.height > 0f) aspect = s.width / s.height
                },
                modifier = Modifier
                    .size(TargetWidth, TargetHeight)
                    .graphicsLayer {
                        val ratio = aspect
                        if (ratio == null) {
                            alpha = 0f
                            return@graphicsLayer
                        }
                        val box = Rect(Offset(0f, 0f), Size(boxW, boxH))
                        val target = Rect(Offset((win.width - boxW) / 2f, (win.height - boxH) / 2f), Size(boxW, boxH))
                        val drawnHere = fit(box, ratio, alignStart = false)
                        val start = fit(current.from, ratio, alignStart = true)
                        val end = fit(target, ratio, alignStart = false)
                        val t = FastOutSlowInEasing.transform(progress.value)
                        val scale = lerp(start.width, end.width, t) / drawnHere.width
                        transformOrigin = TransformOrigin.Center
                        scaleX = scale
                        scaleY = scale
                        translationX = lerp(start.center.x, end.center.x, t) - box.center.x
                        translationY = lerp(start.center.y, end.center.y, t) - box.center.y
                        alpha = layerAlpha.value
                    }
            )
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
        return Rect(Offset(left, top), Size(w, h))
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
