package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import coil3.BitmapImage
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlin.math.PI
import kotlin.math.cos

/** The logo's breath: 1 -> 1.04 -> 1 in 4 s as a sine, so it slows down at both ends; at rest at 0. */
private const val BREATH_PERIOD_MS = 4_000L
private const val BREATH_AMPLITUDE = 0.04f

// The loading screen's logo is there from its first frame (the screen's own 250 ms fade-in brings it):
// a delayed fade left the screen without a logo for most of a quick start (Sonny, 27/12).

/**
 * Fork: a loading screen that takes over from another one (stream screen -> player, 28/12) is a new
 * AsyncImage: without a placeholder its logo and backdrop were blank for ~150 ms and then popped back.
 * One memory-cache key per URL, read back as the placeholder, draws the image from the first frame.
 */
internal fun ImageRequest.Builder.forkSameImageAcrossScreens(url: String): ImageRequest.Builder {
    val key = forkLoadingCacheKey(url)
    return memoryCacheKey(key).placeholderMemoryCacheKey(key)
}

private fun forkLoadingCacheKey(url: String) = "fork_loading_$url"

/**
 * Fork (29/12): the placeholder alone was not enough. AsyncImage draws nothing until its size is resolved
 * after the first layout, and the player's first frames come with a ~200 ms main-thread stall (player
 * setup + GC), so the logo was still blank for ~150 ms. An image the previous loading screen already drew
 * (or by the detail screen) is read from the memory cache during composition and drawn as is, from the very first frame.
 */
@Composable
internal fun ForkLoadingImage(
    model: ImageRequest?,
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    alignment: Alignment = Alignment.Center,
    onError: ((AsyncImagePainter.State.Error) -> Unit)? = null
) {
    val context = LocalContext.current
    val cached: Painter? = remember(context, url) {
        url?.takeIf { it.isNotBlank() }?.let { u ->
            runCatching {
                val cache = context.imageLoader.memoryCache ?: return@runCatching null
                // Same loading screen first; else the copy the detail screen (or a card) already decoded, so a
                // first start that skips the stream screen's loading screen does not wait for the network (29/12).
                val value = cache[MemoryCache.Key(forkLoadingCacheKey(u))]
                    ?: cache.keys
                        .filter { it.key == u || it.key.startsWith(u + "_") }
                        .mapNotNull { cache[it] }
                        .maxByOrNull { it.image.width.toLong() * it.image.height }
                (value?.image as? BitmapImage)?.bitmap?.asImageBitmap()?.let { BitmapPainter(it) }
            }.getOrNull()
        }
    }
    if (cached != null) {
        Image(
            painter = cached,
            contentDescription = contentDescription,
            modifier = modifier,
            alignment = alignment,
            contentScale = contentScale
        )
    } else {
        AsyncImage(
            model = model,
            contentDescription = contentDescription,
            modifier = modifier,
            alignment = alignment,
            contentScale = contentScale,
            onError = onError
        )
    }
}

/** A rebuffer shorter than this (a quick seek) shows nothing, the title does not flash. */
private const val REBUFFER_SHOW_DELAY_MS = 300L
private const val REBUFFER_FADE_MS = 320L

/** Loading screen backdrop and buffering title go away in this, slowing down at the end. */
internal const val FORK_LOGO_EXIT_MS = 400
private const val COME_BACK_MS = 250

/** Breath scale [elapsedMs] after the breath started: 1 at rest, 1.04 at the top (2 s). */
internal fun forkLoadingPulseScale(elapsedMs: Long): Float {
    if (elapsedMs <= 0L) return 1f
    val phase = (elapsedMs % BREATH_PERIOD_MS).toFloat() / BREATH_PERIOD_MS
    return 1f + BREATH_AMPLITUDE * (1f - cos(2.0 * PI * phase).toFloat()) / 2f
}

private fun logoFade(elapsedMs: Long, delayMs: Long, fadeMs: Long): Float =
    FastOutSlowInEasing.transform(((elapsedMs - delayMs).toFloat() / fadeMs).coerceIn(0f, 1f))

/** Frame time the loading screen's logo started: a buffering title taking over goes on from there. */
private object ForkLoadingLogo {
    @Volatile var startNanos: Long = 0L
}

/** Alpha and scale of a loading logo, from the frame clock. */
internal class ForkLogoMotion(initialAlpha: Float) {
    val alpha = mutableFloatStateOf(initialAlpha)
    val scale = mutableFloatStateOf(1f)
}

/**
 * Fork: fade-in and breath of a loading logo, computed from the frame clock while [running].
 * [loadingScreen] = the loading screen's logo: its start time is shared. A buffering title that
 * [continueLoadingScreen] goes on from that start, so alpha and scale match frame by frame and the
 * handover cannot be seen. The loading screen's logo is at full alpha from the start and breathes at once;
 * any other start begins from rest (alpha 0, scale 1) after the rebuffer delay, then fades in.
 */
@Composable
internal fun rememberForkLogoMotion(
    running: Boolean,
    loadingScreen: Boolean,
    continueLoadingScreen: Boolean = false
): ForkLogoMotion {
    // The loading screen's logo is drawn at full alpha from its very first frame, as upstream's
    // animateFloatAsState(1f): the frame loop below only sets it from the second frame, and the player's
    // ~200 ms start-up stall kept that first, logo-less frame on screen (the logo blink, 29/12).
    val motion = remember { ForkLogoMotion(initialAlpha = if (loadingScreen) 1f else 0f) }
    val continueNow by rememberUpdatedState(continueLoadingScreen)
    LaunchedEffect(running) {
        if (!running) {
            motion.alpha.floatValue = 0f
            motion.scale.floatValue = 1f
            return@LaunchedEffect
        }
        var now = withFrameNanos { it }
        val following = !loadingScreen && continueNow && ForkLoadingLogo.startNanos != 0L
        val origin = if (following) ForkLoadingLogo.startNanos else now
        if (loadingScreen) ForkLoadingLogo.startNanos = origin
        val asLoadingScreen = loadingScreen || following
        val delayMs = if (asLoadingScreen) 0L else REBUFFER_SHOW_DELAY_MS
        while (true) {
            val elapsed = (now - origin) / 1_000_000L
            motion.alpha.floatValue = if (asLoadingScreen) 1f else logoFade(elapsed, delayMs, REBUFFER_FADE_MS)
            motion.scale.floatValue = forkLoadingPulseScale(elapsed - delayMs)
            now = withFrameNanos { it }
        }
    }
    return motion
}

private class ForkLoadingHandover {
    // Set while the loading screen was on and the player has been buffering ever since.
    var fromLoadingScreen = false
    // The title now on screen took over from the loading screen: it keeps that screen's brightness.
    var asLoadingScreen = false
}

/**
 * Fork: while the player waits for data (start without the loading screen, a rebuffer, a seek, a
 * source switch) the title's logo, or the title, takes the spinner's place: same spot, size, fade and
 * breath as the loading screen's logo. When the loading screen goes away and the player is still
 * buffering, only its backdrop fades out: the logo underneath goes on from the same start time, so
 * nothing jumps. No logo and no title = the upstream spinner.
 * A rebuffer during playback is dimmed by [controlsBrightness] like the player controls (HDR video);
 * the title that took over from the loading screen keeps that screen's brightness until it fades out.
 * Torrent rebuffers keep their download line under the logo.
 */
@Composable
internal fun ForkBufferingTitle(
    buffering: Boolean,
    loadingScreenShown: Boolean,
    logoUrl: String?,
    title: String?,
    torrentMessage: String?,
    torrentProgress: Float,
    controlsBrightness: Float,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var logoFailed by remember(logoUrl) { mutableStateOf(false) }
    val showLogo = !logoUrl.isNullOrBlank() && !logoFailed
    val showTitle = !showLogo && !title.isNullOrBlank()
    val active = buffering && !loadingScreenShown

    val handover = remember { ForkLoadingHandover() }
    val fromLoadingScreen = active && handover.fromLoadingScreen
    handover.fromLoadingScreen = loadingScreenShown || (handover.fromLoadingScreen && buffering)

    // On screen = buffering, or still fading out after it.
    var shown by remember { mutableStateOf(false) }
    var exiting by remember { mutableStateOf(false) }
    val exitAlpha = remember { Animatable(0f) }
    val visible = active || shown
    val motion = rememberForkLogoMotion(
        running = visible,
        loadingScreen = false,
        continueLoadingScreen = fromLoadingScreen
    )
    LaunchedEffect(active) {
        if (active) {
            shown = true
            if (exiting) {
                // Still fading out: back up from where it is. Faded out: a fresh start from rest.
                if (exitAlpha.value > 0f) exitAlpha.animateTo(1f, tween(COME_BACK_MS))
                exiting = false
            }
        } else if (shown) {
            val from = if (exiting) exitAlpha.value else motion.alpha.floatValue
            exitAlpha.snapTo(from)
            exiting = true
            if (from > 0f) exitAlpha.animateTo(0f, tween(FORK_LOGO_EXIT_MS, easing = LinearOutSlowInEasing))
            // exiting stays on at alpha 0 until the next start: the motion's last frame is never drawn.
            shown = false
        }
    }
    if (fromLoadingScreen) handover.asLoadingScreen = true else if (!visible) handover.asLoadingScreen = false
    val brightness = if (handover.asLoadingScreen) 1f else controlsBrightness
    // Nothing to draw and no logo to keep loaded: no work during playback.
    if (!visible && !showLogo) return

    val logoRequest = remember(context, logoUrl) {
        logoUrl?.takeIf { it.isNotBlank() }?.let { url ->
            ImageRequest.Builder(context).data(url).crossfade(true).forkSameImageAcrossScreens(url).build()
        }
    }
    // Keeps the logo readable on a bright frame without dimming the player controls.
    val shade = remember {
        Brush.radialGradient(0f to Color(0x8C000000), 1f to Color.Transparent, radius = 900f)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = if (exiting) exitAlpha.value else motion.alpha.floatValue }
            .playerControlsBrightness(brightness),
        contentAlignment = Alignment.Center
    ) {
        if (visible) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(shade)
            )
        }
        // Same layout as LoadingOverlay: a centered 320x180 dp logo box.
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                showLogo -> ForkLoadingImage(
                    model = logoRequest,
                    url = logoUrl,
                    contentDescription = null,
                    onError = { logoFailed = true },
                    modifier = Modifier
                        .width(320.dp)
                        .height(180.dp)
                        .graphicsLayer {
                            scaleX = motion.scale.floatValue
                            scaleY = motion.scale.floatValue
                        },
                    contentScale = ContentScale.Fit
                )
                showTitle -> Text(
                    text = title.orEmpty(),
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier = Modifier
                        .padding(horizontal = NuvioTheme.spacing.xl)
                        .graphicsLayer {
                            scaleX = motion.scale.floatValue
                            scaleY = motion.scale.floatValue
                        }
                )
                visible -> Box(
                    modifier = Modifier.size(180.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator()
                }
            }
        }
        if (visible && torrentMessage != null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(y = if (showLogo || showTitle) 120.dp else 86.dp)
                    .padding(horizontal = NuvioTheme.spacing.xl)
            ) {
                Text(
                    text = torrentMessage,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                if (torrentProgress > 0f) {
                    Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
                    Box(
                        modifier = Modifier
                            .width(200.dp)
                            .height(3.dp)
                            .background(
                                color = Color.White.copy(alpha = 0.2f),
                                shape = RoundedCornerShape(NuvioTheme.radii.xxs)
                            )
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(torrentProgress.coerceIn(0f, 1f))
                                .height(3.dp)
                                .background(
                                    color = Color.White.copy(alpha = 0.85f),
                                    shape = RoundedCornerShape(NuvioTheme.radii.xxs)
                                )
                        )
                    }
                }
            }
        }
    }
}
