package com.nuvio.tv.ui.screens.detail

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.core.player.AutoPlayPriority
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.ui.screens.player.nextSourceFallbackCandidate
import com.nuvio.tv.ui.screens.player.sourceFallbackKey
import com.nuvio.tv.core.streams.StreamBadgePresentation
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.data.local.StreamLinkCacheDataStore
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.StreamBadge
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.ui.components.StreamBadgeChips
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fork feature (sonnysini): source prefetch on the detail page.
 *
 * While the detail page is open the source search for the Play target starts in the
 * background, with exactly the parameters the stream screen will use, so the stream
 * screen joins the running (or finished) search of [StreamRepository] instead of
 * starting a new one. The hero's Play button shows the progress (a light running around it,
 * then a bolt); the picked source's badges appear under the loading screen's logo after Play.
 * Only when autoplay is on.
 * Leaving the page drops a search that is still running.
 *
 * Kept in its own file so upstream rebases stay simple.
 */
sealed interface SourcePrefetchState {
    data object Hidden : SourcePrefetchState
    data class Searching(val level: Int?, val preparing: Boolean = false) : SourcePrefetchState
    data class Ready(
        val sourceName: String,
        val badges: List<StreamBadge>,
        val fileSizeBytes: Long?,
        val showFileSizeBadge: Boolean
    ) : SourcePrefetchState
    data object NotFound : SourcePrefetchState
}

private data class PrefetchTarget(
    val type: String,
    val videoId: String,
    val contentId: String,
    val season: Int?,
    val episode: Int?
)

@HiltViewModel
class SourcePrefetchViewModel @Inject constructor(
    private val streamRepository: StreamRepository,
    private val addonRepository: AddonRepository,
    private val playerSettingsDataStore: PlayerSettingsDataStore,
    private val streamLinkCacheDataStore: StreamLinkCacheDataStore,
    private val bingeGroupCacheDataStore: BingeGroupCacheDataStore,
    private val streamBadgePresentation: StreamBadgePresentation,
    private val streamBadgeSettingsDataStore: StreamBadgeSettingsDataStore,
    private val serverStreams: ServerStreams
) : ViewModel() {

    private val _state = MutableStateFlow<SourcePrefetchState>(SourcePrefetchState.Hidden)
    val state: StateFlow<SourcePrefetchState> = _state.asStateFlow()

    private var target: PrefetchTarget? = null
    private var bingeGroupOfTarget: String? = null
    private var job: Job? = null
    private var prewarmJob: Job? = null
    // The check only appears once the picked link is also resolved and its tail prefetched.
    private var pendingReady: SourcePrefetchState.Ready? = null
    private var prewarmDone = false
    // The link the check stands for, left out of the backup sources.
    private var pickedUrl: String? = null
    private var pickedStream: Stream? = null
    /** Backup sources checked after the first one (the home Continue Watching prefetch asks for fewer). */
    var backupSources: Int = BACKUP_SOURCES
    /** Fork: room for a big Matroska index on the detail page; Continue Watching keeps the fixed tail. */
    var maxTailBytes: Int = com.nuvio.tv.ui.screens.player.ForkLinkPrewarm.MAX_TAIL_BYTES

    fun start(type: String, videoId: String, contentId: String, season: Int?, episode: Int?) {
        val next = PrefetchTarget(type, videoId, contentId, season, episode)
        if (next == target) return
        val previous = target
        val previousBingeGroup = bingeGroupOfTarget
        target = next
        job?.cancel()
        prewarmJob?.cancel()
        pendingReady = null
        prewarmDone = false
        pickedUrl = null
        pickedStream = null
        previous?.let { cancelSearch(it, previousBingeGroup) }
        ForkTiming.mark("PREFETCH start ${next.type} ${next.videoId}")
        _state.value = SourcePrefetchState.Hidden
        job = viewModelScope.launch { run(next) }
    }

    private suspend fun run(t: PrefetchTarget) {
        val settings = playerSettingsDataStore.playerSettings.first()
        // Same gate as the stream screen's direct autoplay flow.
        if (settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL) return
        if (settings.streamAutoPlayMode == StreamAutoPlayMode.REGEX_MATCH &&
            !com.nuvio.tv.core.player.StreamAutoPlayPolicy.isRegexSelectionConfigured(settings.streamAutoPlayRegex)
        ) return

        val showFileSize = streamBadgeSettingsDataStore.settings.first().showFileSizeBadges
        var cachedLink: com.nuvio.tv.data.local.CachedStreamLink? = null

        // "Reuse last link": the stream screen plays the cached link straight away.
        if (settings.streamReuseLastLinkEnabled) {
            val cached = streamLinkCacheDataStore.getValid(
                contentKey = "${t.type.lowercase()}|${t.videoId}",
                maxAgeMs = settings.streamReuseLastLinkCacheHours * 60L * 60L * 1000L
            )
            if (cached != null) {
                cachedLink = cached
                publishReady(
                    SourcePrefetchState.Ready(
                        sourceName = cached.addonName ?: cached.streamName,
                        badges = emptyList(),
                        fileSizeBytes = cached.videoSize,
                        showFileSizeBadge = showFileSize
                    ),
                    url = cached.url,
                    headers = cached.headers
                )
            }
        }

        val isNativeServerRequest = serverStreams.isNativeRequest(t.videoId)
        val installedAddonOrder = if (isNativeServerRequest) {
            emptyList()
        } else {
            addonRepository.getInstalledAddons().first().enabledAddons().map { it.displayName }
        }
        val serverSourceNames = serverStreams.sources(t.type, t.videoId, t.season, t.episode).map { it.name }
        val preferredServerNames = serverStreams.preferredSourceNames(t.type, t.videoId)
        // Must match the stream screen, it is part of the shared search key.
        val persistedBingeGroup = if (settings.streamAutoPlayPreferBingeGroupForNextEpisode &&
            settings.streamAutoPlayReuseBingeGroup
        ) {
            bingeGroupCacheDataStore.get(t.contentId)
        } else null
        bingeGroupOfTarget = persistedBingeGroup

        val expectedSources = (installedAddonOrder + serverSourceNames).toSet()
        ForkTiming.mark(
            "SEARCH start cached=${cachedLink != null} sources=" +
                expectedSources.joinToString { "$it(L${AutoPlayPriority.levelOf(it)})" }
        )
        val seenSources = hashSetOf<String>()
        var pickLogged = false
        if (cachedLink == null) {
            _state.value = SourcePrefetchState.Searching(currentLevel(expectedSources))
        }

        var lastGroups: List<AddonStreams> = emptyList()
        var shown = cachedLink != null
        // The cached link carries no badges: once the search returns the same link,
        // show it again with the stream's own badges.
        var cachedLinkMatched = cachedLink == null

        suspend fun pick(groups: List<AddonStreams>): Stream? {
            val ordered = StreamAutoPlaySelector.orderAddonStreams(groups, installedAddonOrder, preferredServerNames)
            return StreamAutoPlaySelector.selectAutoPlayStream(
                streams = ordered.flatMap { it.streams },
                mode = settings.streamAutoPlayMode,
                regexPattern = settings.streamAutoPlayRegex,
                source = settings.streamAutoPlaySource,
                installedAddonNames = installedAddonOrder.toSet(),
                selectedAddons = settings.streamAutoPlaySelectedAddons,
                selectedPlugins = settings.streamAutoPlaySelectedPlugins,
                preferredBingeGroup = persistedBingeGroup,
                preferBingeGroupInSelection = persistedBingeGroup != null
            )
        }

        suspend fun show(stream: Stream) {
            val badged = withContext(Dispatchers.Default) {
                streamBadgePresentation.apply(
                    listOf(AddonStreams(addonName = stream.addonName, addonLogo = null, streams = listOf(stream)))
                ).firstOrNull()?.streams?.firstOrNull() ?: stream
            }
            publishReady(
                SourcePrefetchState.Ready(
                    sourceName = badged.addonName,
                    badges = badged.badges,
                    fileSizeBytes = badged.behaviorHints?.videoSize,
                    showFileSizeBadge = showFileSize
                ),
                url = stream.getStreamUrl().also { pickedStream = stream },
                headers = stream.behaviorHints?.proxyHeaders?.request
            )
            shown = true
        }

        streamRepository.getStreamsFromAllAddons(
            type = t.type,
            videoId = t.videoId,
            season = t.season,
            episode = t.episode,
            priorityBingeGroup = persistedBingeGroup
        ).collect { result ->
            if (result !is NetworkResult.Success) return@collect
            val cached = cachedLink
            if (!cachedLinkMatched && cached != null) {
                result.data.asSequence().flatMap { it.streams.asSequence() }.firstOrNull { stream ->
                    (cached.url.isNotBlank() && stream.url == cached.url) ||
                        (cached.infoHash != null && stream.infoHash.equals(cached.infoHash, ignoreCase = true)) ||
                        (cached.filename != null && stream.behaviorHints?.filename == cached.filename)
                }?.let { match ->
                    cachedLinkMatched = true
                    show(match)
                }
            }
            lastGroups = result.data
            val responded = result.data.mapTo(hashSetOf()) { it.addonName }
            val pending = expectedSources - responded
            result.data.filter { seenSources.add(it.addonName) }.forEach { group ->
                ForkTiming.mark(
                    "ADDON ${group.addonName}(L${AutoPlayPriority.levelOf(group.addonName)}) " +
                        "streams=${group.streams.size} pending=${pending.size}"
                )
            }
            if (shown) return@collect
            if (AutoPlayPriority.isActive) {
                val candidate = pick(result.data)
                val allStreams = result.data.flatMap { it.streams }
                if (candidate != null && AutoPlayPriority.isSettled(candidate, allStreams, pending)) {
                    ForkTiming.mark(
                        "PICK settled ${candidate.addonName}(L${AutoPlayPriority.levelOf(candidate.addonName)}) " +
                            "still pending=" + pending.joinToString { "$it(L${AutoPlayPriority.levelOf(it)})" }
                    )
                    show(candidate)
                    return@collect
                }
                if (candidate != null && !pickLogged) {
                    pickLogged = true
                    ForkTiming.mark(
                        "PICK waiting: candidate ${candidate.addonName}(L${AutoPlayPriority.levelOf(candidate.addonName)}) " +
                            "blocked by " + pending.joinToString { "$it(L${AutoPlayPriority.levelOf(it)})" }
                    )
                }
            }
            _state.value = SourcePrefetchState.Searching(currentLevel(pending))
        }
        // Search finished (or every result came from the cache).
        ForkTiming.mark(
            "SEARCH done, never answered=" +
                (expectedSources - seenSources).joinToString { "$it(L${AutoPlayPriority.levelOf(it)})" }
        )
        if (!shown) {
            val finalPick = pick(lastGroups)
            ForkTiming.mark("PICK at search end ${finalPick?.addonName}")
            if (finalPick != null) show(finalPick) else _state.value = SourcePrefetchState.NotFound
        }
        // Once the first link is prepared, check the next ones the player fallback would try.
        if (settings.streamAutoPlayFallbackActive && lastGroups.isNotEmpty()) {
            prewarmJob?.join()
            if (!prewarmDone) return
            val ordered = StreamAutoPlaySelector.orderAddonStreams(lastGroups, installedAddonOrder, preferredServerNames)
            prewarmBackups(ordered.flatMap { it.streams }, settings, installedAddonOrder.toSet())
        }
    }

    /**
     * Resolves and checks (1 byte, no tail) the next [BACKUP_SOURCES] sources in the order the
     * player fallback picks them, one at a time. Placeholders and courtesy clips are marked dead so
     * the fallback skips them; live links are remembered resolved, so a fallback opens them at once.
     */
    private suspend fun prewarmBackups(
        streams: List<Stream>,
        settings: com.nuvio.tv.data.local.PlayerSettings,
        installedAddonNames: Set<String>
    ) {
        val primary = pickedStream?.takeIf { it.getStreamUrl() == pickedUrl }
        val tried = mutableSetOf<String>()
        pickedUrl?.let { tried += "url:$it" }
        primary?.let { tried += it.sourceFallbackKey() }
        // Not capped by the fallback count: the ready links also serve a manual source switch.
        val wanted = backupSources
        var alive = 0
        var checked = 0
        while (alive < wanted && checked < wanted * 2) {
            val next = nextSourceFallbackCandidate(
                streams = streams,
                settings = settings,
                installedAddonNames = installedAddonNames,
                triedKeys = tried,
                failedAddonName = primary?.addonName,
                failedInfoHash = primary?.getEffectiveInfoHash()
            ) ?: break
            tried += next.sourceFallbackKey()
            checked++
            val url = next.getStreamUrl()
            if (url.isNullOrBlank()) continue
            val placeholder = withTimeoutOrNull(PREWARM_TIMEOUT_MS) {
                com.nuvio.tv.ui.screens.player.ForkLinkPrewarm.prewarm(
                    url, next.behaviorHints?.proxyHeaders?.request, withTail = false
                )
            }
            android.util.Log.i("ForkPrewarm", "BACKUP #$checked ${next.addonName} dead=$placeholder")
            if (placeholder == null) alive++
        }
    }

    /**
     * Shows [ready] once the first link is prepared for the player (see ForkLinkPrewarm): resolved
     * and its tail prefetched. Until then the card says "Preparo il flusso…". The preparation
     * starts as soon as the source is picked. A later
     * Ready (the cached link getting its badges) only replaces the pending one.
     */
    private fun publishReady(ready: SourcePrefetchState.Ready, url: String?, headers: Map<String, String>?) {
        if (prewarmDone) {
            _state.value = ready
            return
        }
        pendingReady = ready
        if (prewarmJob?.isActive == true) return
        pickedUrl = url
        if (url.isNullOrBlank()) {
            prewarmDone = true
            _state.value = ready
            return
        }
        _state.value = SourcePrefetchState.Searching(level = null, preparing = true)
        ForkTiming.mark("PREWARM start ${ready.sourceName}")
        prewarmJob = viewModelScope.launch {
            val placeholder = withTimeoutOrNull(PREWARM_TIMEOUT_MS) {
                com.nuvio.tv.ui.screens.player.ForkLinkPrewarm.prewarm(url, headers, maxTailBytes = maxTailBytes)
            }
            ForkTiming.mark("PREWARM done placeholder=$placeholder -> READY")
            if (placeholder != null) {
                // AIOStreams placeholder video (torrent not ready...): the link is now marked dead,
                // so the autoplay pick skips it. Drop it from "reuse last link" too and pick again;
                // the finished search is shared, so this sends no new requests to the addons.
                android.util.Log.w("ForkPrewarm", "detail pick was a placeholder ($placeholder), picking the next source")
                target?.let { t ->
                    val key = "${t.type.lowercase()}|${t.videoId}"
                    if (streamLinkCacheDataStore.getValid(key, Long.MAX_VALUE)?.url == url) {
                        streamLinkCacheDataStore.remove(key)
                    }
                }
                pendingReady = null
                prewarmDone = false
                val t = target ?: return@launch
                job?.cancel()
                job = viewModelScope.launch { run(t) }
                return@launch
            }
            prewarmDone = true
            pendingReady?.let { _state.value = it }
        }
    }

    /** Highest-priority level among sources still searching, null without levels. */
    private fun currentLevel(pendingSources: Collection<String>): Int? {
        if (!AutoPlayPriority.isActive) return null
        return pendingSources.map { AutoPlayPriority.levelOf(it) }
            .filter { it <= AutoPlayPriority.MAX_LEVEL }
            .minOrNull()
    }

    private fun cancelSearch(t: PrefetchTarget, bingeGroup: String?) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            withContext(NonCancellable) {
                streamRepository.cancelStreamSearch(t.type, t.videoId, t.season, t.episode, bingeGroup)
            }
        }
    }

    override fun onCleared() {
        job?.cancel()
        prewarmJob?.cancel()
        target?.let { cancelSearch(it, bingeGroupOfTarget) }
        super.onCleared()
    }
}


// ---------------------------------------------------------------------------------------------
// UI: the search shows on the hero's own Play button (a light running around it, then a bolt
// in place of the play icon once the link is prepared). The prepared stream's quality badges
// and size appear under the title logo of the loading screen after Play. Nothing here takes
// focus and the detail page keeps upstream's layout.
// ---------------------------------------------------------------------------------------------

/** Backup sources checked after the first one; up to twice as many checks when some turn out dead. */
private const val BACKUP_SOURCES = 4
private const val PREWARM_TIMEOUT_MS = 10_000L

/** Starts the prefetch for the hero's Play target and hands its state to [ForkPlayPrefetch]. */
@Composable
fun SourcePrefetchInfo(
    type: String,
    videoId: String,
    contentId: String,
    season: Int?,
    episode: Int?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    viewModel: SourcePrefetchViewModel = hiltViewModel()
) {
    LaunchedEffect(type, videoId, contentId, season, episode, enabled) {
        if (enabled) viewModel.start(type, videoId, contentId, season, episode)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val shown = if (enabled) state else SourcePrefetchState.Hidden
    val owner = remember { Any() }
    LaunchedEffect(shown) { ForkPlayPrefetch.publish(owner, shown) }
    androidx.compose.runtime.DisposableEffect(owner) {
        onDispose { ForkPlayPrefetch.release(owner) }
    }
}

/**
 * Fork: what the hero's Play button and the loading screen draw for the source prefetch.
 * The detail page on screen publishes its state here (owner token, so a page being disposed
 * after the next one appeared does not wipe it).
 */
object ForkPlayPrefetch {
    private var state by mutableStateOf<SourcePrefetchState>(SourcePrefetchState.Hidden)
    private var owner: Any? = null

    private class Armed(val ready: SourcePrefetchState.Ready, val at: Long)
    @Volatile private var armed: Armed? = null
    /** Badges stay valid for the loading screens of the Play press that armed them. */
    private const val ARMED_MS = 60_000L

    private val RingGap = 5.dp
    private val RingStroke = 2.5.dp
    private const val FOCUSED_SCALE = 1.1f
    private const val LAP_MS = 1_300
    private const val COMET_FRACTION = 0.24f

    internal fun publish(token: Any, value: SourcePrefetchState) {
        owner = token
        state = value
    }

    internal fun release(token: Any) {
        if (owner === token) {
            owner = null
            state = SourcePrefetchState.Hidden
        }
    }

    /** Called on Play: the loading screens that follow show this stream's badges. */
    fun arm() {
        armed = (state as? SourcePrefetchState.Ready)?.let {
            Armed(it, android.os.SystemClock.elapsedRealtime())
        }
    }

    /**
     * Light running around the Play button while the search runs; when the link is ready the
     * ring closes with a short flash and fades. Drawn outside the button, scaled with its focus.
     */
    @Composable
    fun playRing(active: Boolean): Modifier {
        if (!active) return Modifier
        val current = state
        val searching = current is SourcePrefetchState.Searching
        val ready = current is SourcePrefetchState.Ready
        var focused by remember { mutableStateOf(false) }
        val scale = animateFloatAsState(if (focused) FOCUSED_SCALE else 1f, tween(150), label = "forkRingScale")
        val runAlpha = animateFloatAsState(if (searching) 1f else 0f, tween(300), label = "forkRingAlpha")
        val flash = remember { Animatable(0f) }
        var sawSearching by remember { mutableStateOf(false) }
        LaunchedEffect(searching, ready) {
            if (searching) {
                sawSearching = true
            } else if (ready && sawSearching) {
                sawSearching = false
                flash.snapTo(0f)
                flash.animateTo(1f, tween(350, easing = FastOutSlowInEasing))
                flash.animateTo(2f, tween(600))
            }
        }
        val running = searching || runAlpha.value > 0f
        val phase = if (running) {
            rememberInfiniteTransition(label = "forkRing").animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(LAP_MS, easing = LinearEasing)),
                label = "forkRingPhase"
            )
        } else null
        val path = remember { androidx.compose.ui.graphics.Path() }
        val segment = remember { androidx.compose.ui.graphics.Path() }
        val measure = remember { androidx.compose.ui.graphics.PathMeasure() }
        return Modifier
            .onFocusChanged { focused = it.hasFocus || it.isFocused }
            .drawWithContent {
                drawContent()
                val run = runAlpha.value
                val f = flash.value
                if (run <= 0f && (f <= 0f || f >= 2f)) return@drawWithContent
                val gap = RingGap.toPx()
                val stroke = RingStroke.toPx()
                val w = size.width + gap * 2
                val h = size.height + gap * 2
                path.reset()
                path.addRoundRect(
                    androidx.compose.ui.geometry.RoundRect(
                        left = -gap, top = -gap, right = -gap + w, bottom = -gap + h,
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(h / 2f)
                    )
                )
                measure.setPath(path, false)
                val length = measure.length
                scale(scale.value) {
                    if (run > 0f) {
                        drawPath(path, Color.White.copy(alpha = 0.22f * run), style = Stroke(width = stroke))
                        val start = (phase?.value ?: 0f) * length
                        val end = start + length * COMET_FRACTION
                        segment.reset()
                        measure.getSegment(start, minOf(end, length), segment, true)
                        if (end > length) measure.getSegment(0f, end - length, segment, true)
                        drawPath(segment, Color.White.copy(alpha = 0.28f * run), style = Stroke(width = stroke * 3.2f, cap = StrokeCap.Round))
                        drawPath(segment, Color.White.copy(alpha = run), style = Stroke(width = stroke, cap = StrokeCap.Round))
                    }
                    if (f > 0f && f < 2f) {
                        val alpha = if (f <= 1f) 1f else 2f - f
                        segment.reset()
                        measure.getSegment(0f, length * f.coerceAtMost(1f), segment, true)
                        drawPath(segment, Color.White.copy(alpha = 0.3f * alpha), style = Stroke(width = stroke * 3.2f, cap = StrokeCap.Round))
                        drawPath(segment, Color.White.copy(alpha = alpha), style = Stroke(width = stroke, cap = StrokeCap.Round))
                    }
                }
            }
    }

    /** The Play button's icon: upstream's play icon, a bolt once the prepared link is ready. */
    @Composable
    fun PlayIcon(default: androidx.compose.ui.graphics.painter.Painter, active: Boolean) {
        val ready = active && state is SourcePrefetchState.Ready
        AnimatedContent(
            targetState = ready,
            transitionSpec = {
                (fadeIn(tween(200, delayMillis = 100)) + scaleIn(tween(300), initialScale = 0.3f)) togetherWith
                    (fadeOut(tween(150)) + androidx.compose.animation.scaleOut(tween(150), targetScale = 0.3f))
            },
            contentAlignment = Alignment.Center,
            label = "forkPlayIcon"
        ) { isReady ->
            if (isReady) {
                Icon(imageVector = Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(20.dp))
            } else {
                Icon(painter = default, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }

    /** Quality badges and size of the stream being started, under the loading screen's logo. */
    @Composable
    fun LoadingBadges() {
        val shown = armed?.takeIf {
            android.os.SystemClock.elapsedRealtime() - it.at < ARMED_MS
        }?.ready ?: return
        val size = shown.fileSizeBytes?.takeIf { shown.showFileSizeBadge && it > 0 }
        if (shown.badges.isEmpty() && size == null) return
        val alpha = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(300)
            alpha.animateTo(1f, tween(400))
        }
        Row(
            modifier = Modifier
                .offset(y = 96.dp)
                .graphicsLayer {
                    this.alpha = alpha.value
                    translationY = (1f - alpha.value) * 8.dp.toPx()
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)
        ) {
            StreamBadgeChips(
                badges = shown.badges,
                showFileSizeBadge = false,
                modifier = Modifier.layout { measurable, constraints ->
                    // The chips fill their width in lists; here they take only what they need.
                    val placeable = measurable.measure(
                        constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity, minHeight = 0)
                    )
                    val width = placeable.width.coerceAtMost(constraints.maxWidth)
                    layout(width, placeable.height) { placeable.place(0, 0) }
                }
            )
            if (size != null) SizeChip(size)
        }
    }
}

/** The file size, drawn like an outlined quality badge: white outline and bold white text. */
@Composable
private fun SizeChip(bytes: Long) {
    val gib = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    val label = if (gib >= 1.0) {
        String.format(java.util.Locale.ITALY, "%.1f GB", gib)
    } else {
        String.format(java.util.Locale.ITALY, "%d MB", (bytes / (1024L * 1024L)))
    }
    Box(
        modifier = Modifier
            .height(20.dp)
            .border(1.5.dp, Color.White, RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 1
        )
    }
}
