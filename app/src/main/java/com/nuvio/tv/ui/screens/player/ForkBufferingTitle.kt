package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.core.Animatable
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
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/** Same pulse as the loading screen's logo: 1 -> 1.04 in 2 s and back, linear. */
private const val PULSE_HALF_PERIOD_MS = 2_000L
private const val PULSE_AMPLITUDE = 0.04f

/** A rebuffer shorter than this (a quick seek) shows nothing, the title does not flash. */
private const val REBUFFER_SHOW_DELAY_MS = 300L
private const val FADE_IN_MS = 250
private const val FADE_OUT_MS = 200

/** The pulse at [nowMs] on a clock shared by every logo: two logos on screen together pulse as one. */
internal fun forkLoadingPulseScale(nowMs: Long): Float {
    val t = Math.floorMod(nowMs, PULSE_HALF_PERIOD_MS * 2).toFloat() / PULSE_HALF_PERIOD_MS
    val wave = if (t <= 1f) t else 2f - t
    return 1f + PULSE_AMPLITUDE * wave
}

/**
 * Fork: the loading logo's pulse on the frame clock ([forkLoadingPulseScale]), only while [running].
 * The loading screen and [ForkBufferingTitle] both use it, so when one hands over to the other the
 * logo does not jump.
 */
@Composable
internal fun rememberForkLoadingPulse(running: Boolean = true): State<Float> {
    val scale = remember { mutableFloatStateOf(1f) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        while (true) {
            withFrameNanos { frameNanos -> scale.floatValue = forkLoadingPulseScale(frameNanos / 1_000_000L) }
        }
    }
    return scale
}

private class ForkLoadingHandover {
    // Set while the loading screen was on and the player has been buffering ever since.
    var fromLoadingScreen = false
    // The title now on screen took over from the loading screen: it keeps that screen's brightness.
    var asLoadingScreen = false
}

/**
 * Fork: while the player waits for data (start without the loading screen, a rebuffer, a seek, a
 * source switch) the title's logo, or the title, takes the spinner's place: same spot, size and pulse
 * as the loading screen's logo. When the loading screen goes away and the player is still buffering,
 * only its backdrop fades out: the logo underneath is already there, at full alpha and in step with
 * the pulse, so nothing jumps. No logo and no title = the upstream spinner.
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

    val alpha = remember { Animatable(0f) }
    LaunchedEffect(active, fromLoadingScreen) {
        when {
            active && fromLoadingScreen -> alpha.snapTo(1f)
            active -> {
                delay(REBUFFER_SHOW_DELAY_MS)
                alpha.animateTo(1f, tween(FADE_IN_MS))
            }
            else -> alpha.animateTo(0f, tween(FADE_OUT_MS))
        }
    }
    // The handover frame is drawn at full alpha already, not one frame later.
    val shownAlpha = if (fromLoadingScreen) 1f else alpha.value
    val visible = active || shownAlpha > 0f
    if (fromLoadingScreen) handover.asLoadingScreen = true else if (shownAlpha == 0f) handover.asLoadingScreen = false
    val brightness = if (handover.asLoadingScreen) 1f else controlsBrightness
    // Nothing to draw and no logo to keep loaded: no work during playback.
    if (!visible && !showLogo) return
    val pulse by rememberForkLoadingPulse(running = visible)

    val logoRequest = remember(context, logoUrl) {
        logoUrl?.takeIf { it.isNotBlank() }?.let { url ->
            ImageRequest.Builder(context).data(url).crossfade(true).build()
        }
    }
    // Keeps the logo readable on a bright frame without dimming the player controls.
    val shade = remember {
        Brush.radialGradient(0f to Color(0x8C000000), 1f to Color.Transparent, radius = 900f)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = shownAlpha }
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
                showLogo -> AsyncImage(
                    model = logoRequest,
                    contentDescription = null,
                    onError = { logoFailed = true },
                    modifier = Modifier
                        .width(320.dp)
                        .height(180.dp)
                        .graphicsLayer {
                            scaleX = pulse
                            scaleY = pulse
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
                            scaleX = pulse
                            scaleY = pulse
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
