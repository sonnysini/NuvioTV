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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.nuvio.tv.domain.model.StreamBehaviorHints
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
 * starting a new one. A round button next to the hero actions shows the progress; the
 * picked source's badges appear under the hero actions once its link is ready.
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

/**
 * Fork: the prepared links already shown in this app session, by "type|videoId". Coming back to
 * a detail page whose link was ready shows the bolt and the badges at once, without the search
 * animations; the live search still runs and replaces them (or removes them when the link died).
 */
internal object ForkPrefetchMemory {
    private val ready = mutableStateMapOf<String, SourcePrefetchState.Ready>()
    fun key(type: String, videoId: String) = "${type.lowercase()}|$videoId"
    fun get(key: String): SourcePrefetchState.Ready? = ready[key]
    fun put(key: String, value: SourcePrefetchState.Ready) { ready[key] = value }
    fun remove(key: String) { ready.remove(key) }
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

    private val _state = object {
        private val flow = MutableStateFlow<SourcePrefetchState>(SourcePrefetchState.Hidden)
        val asFlow: StateFlow<SourcePrefetchState> get() = flow
        var value: SourcePrefetchState
            get() = flow.value
            set(v) {
                flow.value = v
                // Fork: remember the shown link for this session, forget it when it is gone.
                val t = target ?: return
                val key = ForkPrefetchMemory.key(t.type, t.videoId)
                when (v) {
                    is SourcePrefetchState.Ready -> ForkPrefetchMemory.put(key, v)
                    SourcePrefetchState.NotFound -> ForkPrefetchMemory.remove(key)
                    else -> Unit
                }
            }
        fun asStateFlow() = asFlow
    }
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
    // Fork: stream and link of the pending Ready, for the badges read from the file header.
    private var pendingStream: Stream? = null
    private var pendingUrl: String? = null
    private var pendingHeaders: Map<String, String>? = null
    private var pickedHeaders: Map<String, String>? = null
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
        pickedHeaders = null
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
                var cachedProbe: Stream? = null
                // The cache keeps no badges: match them again on the cached name/description/filename.
                val cachedBadges = withContext(Dispatchers.Default) {
                    runCatching {
                        val probe = Stream(
                            name = cached.streamName,
                            title = cached.releaseTitle,
                            description = cached.streamDescription,
                            url = cached.url,
                            ytId = null,
                            infoHash = cached.infoHash,
                            fileIdx = cached.fileIdx,
                            externalUrl = null,
                            behaviorHints = StreamBehaviorHints(
                                notWebReady = null,
                                bingeGroup = cached.bingeGroup,
                                countryWhitelist = null,
                                proxyHeaders = null,
                                videoSize = cached.videoSize,
                                filename = cached.filename
                            ),
                            addonName = cached.addonName ?: cached.streamName,
                            addonLogo = null
                        )
                        cachedProbe = probe
                        streamBadgePresentation.apply(
                            listOf(AddonStreams(addonName = probe.addonName, addonLogo = null, streams = listOf(probe)))
                        ).firstOrNull()?.streams?.firstOrNull()?.badges
                    }.getOrNull().orEmpty()
                }
                publishReady(
                    SourcePrefetchState.Ready(
                        sourceName = cached.addonName ?: cached.streamName,
                        badges = cachedBadges,
                        fileSizeBytes = cached.videoSize,
                        showFileSizeBadge = showFileSize
                    ),
                    url = cached.url,
                    headers = cached.headers,
                    stream = cachedProbe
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
                headers = stream.behaviorHints?.proxyHeaders?.request,
                stream = stream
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
    private fun publishReady(
        ready: SourcePrefetchState.Ready,
        url: String?,
        headers: Map<String, String>?,
        stream: Stream? = null
    ) {
        if (prewarmDone) {
            _state.value = ready
            viewModelScope.launch {
                val refined = withHeaderBadges(ready, stream, url, headers)
                if (refined !== ready && _state.value === ready) _state.value = refined
            }
            return
        }
        pendingReady = ready
        pendingStream = stream
        pendingUrl = url
        pendingHeaders = headers
        if (prewarmJob?.isActive == true) return
        pickedUrl = url
        pickedHeaders = headers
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
                target?.let { ForkPrefetchMemory.remove(ForkPrefetchMemory.key(it.type, it.videoId)) }
                val t = target ?: return@launch
                job?.cancel()
                job = viewModelScope.launch { run(t) }
                return@launch
            }
            prewarmDone = true
            pendingReady?.let { _state.value = withHeaderBadges(it, pendingStream, pendingUrl, pendingHeaders) }
        }
    }

    /**
     * Fork: [ready] with the badges the file header confirms (resolution, codec, HDR/Dolby Vision,
     * audio), read by the prewarm. Unchanged when the header is unknown (not Matroska, not prewarmed).
     */
    private suspend fun withHeaderBadges(
        ready: SourcePrefetchState.Ready,
        stream: Stream?,
        url: String?,
        headers: Map<String, String>?
    ): SourcePrefetchState.Ready {
        if (stream == null) {
            android.util.Log.i("ForkPrewarm", "HEADER BADGES skipped: no stream")
            return ready
        }
        // A later Ready (the search finding the cached link again) can carry a fresh url for the
        // same file: fall back to the link the prewarm actually read.
        val prewarm = com.nuvio.tv.ui.screens.player.ForkLinkPrewarm
        val media = url?.takeIf { it.isNotBlank() }?.let { prewarm.headMediaFor(it, headers) }
            ?: pickedUrl?.takeIf { it.isNotBlank() }?.let { prewarm.headMediaFor(it, pickedHeaders) }
        if (media == null) {
            android.util.Log.i("ForkPrewarm", "HEADER BADGES skipped: no header for this link (sameAsPicked=${url == pickedUrl})")
            return ready
        }
        val metadata = listOfNotNull(
            stream.behaviorHints?.filename,
            stream.name,
            stream.title,
            stream.description
        ).filter { it.isNotBlank() }
        val texts = com.nuvio.tv.ui.screens.player.ForkStreamIndex.headerBadgeTexts(media, metadata)
        val badges = runCatching {
            streamBadgePresentation.headerBadges(stream, texts, media.trustRange)
        }.onFailure { android.util.Log.w("ForkPrewarm", "HEADER BADGES failed: ${it.javaClass.simpleName}") }
            .getOrNull() ?: return ready
        android.util.Log.i("ForkPrewarm", "HEADER BADGES $texts trustRange=${media.trustRange} -> ${badges.map { it.name }}")
        return ready.copy(badges = badges)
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
// UI: the search runs inside a round button at the end of the hero actions (spinner, then a
// bolt once the link is prepared). When the link is ready the stream's quality badges and its
// size appear between the hero actions and the director line: the hero grows by the row, so
// the logo and the buttons stay where they are and the text below moves down. Nothing here
// takes focus. The loading screens stay upstream's.
// ---------------------------------------------------------------------------------------------

/** Backup sources checked after the first one; up to twice as many checks when some turn out dead. */
private const val BACKUP_SOURCES = 4
private const val PREWARM_TIMEOUT_MS = 10_000L
/** Height of the badge row (the stream list's chip height). */
private val BADGE_ROW_HEIGHT = 20.dp
/** Same gap as between the title logo and the hero actions (upstream logo bottom padding, spacing.lg). */
private val BADGE_ROW_TOP = 16.dp
/** Extra room under the badges: with the upstream 16dp spacer the director line sits 20dp below. */
private val BADGE_ROW_BOTTOM = 4.dp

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
    if (!enabled) return
    // Fork: a link already prepared in this session shows the bolt straight away.
    val remembered = ForkPrefetchMemory.get(ForkPrefetchMemory.key(type, videoId))
    when (state) {
        is SourcePrefetchState.Ready -> PrefetchButton(ready = true, modifier = modifier)
        is SourcePrefetchState.Searching, SourcePrefetchState.Hidden ->
            if (remembered != null) PrefetchButton(ready = true, modifier = modifier)
            else if (state is SourcePrefetchState.Searching) PrefetchButton(ready = false, modifier = modifier)
        SourcePrefetchState.NotFound -> Unit
    }
}

/**
 * Height the badge row takes under the hero actions: none until the prepared link is ready.
 * The hero grows by the same amount (upstream animates both over 600 ms), so the logo and the
 * buttons stay put while the director line and what follows move down.
 * Shares the page's [SourcePrefetchViewModel] with [SourcePrefetchInfo].
 */
@Composable
fun sourcePrefetchBadgeSpace(
    enabled: Boolean,
    type: String,
    videoId: String,
    viewModel: SourcePrefetchViewModel = hiltViewModel()
): Dp {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Fork: a link already prepared in this session keeps its room from the first frame, so the
    // hero does not grow again (upstream animates its height only when the target changes).
    val remembered = ForkPrefetchMemory.get(ForkPrefetchMemory.key(type, videoId))
    val show = state is SourcePrefetchState.Ready ||
        (remembered != null && state != SourcePrefetchState.NotFound)
    return if (enabled && show) BADGE_ROW_HEIGHT + BADGE_ROW_TOP + BADGE_ROW_BOTTOM else 0.dp
}

/** The prepared stream's quality badges and size, between the hero actions and the director line. */
@Composable
fun SourcePrefetchBadges(
    space: Dp,
    type: String,
    videoId: String,
    viewModel: SourcePrefetchViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val remembered = ForkPrefetchMemory.get(ForkPrefetchMemory.key(type, videoId))
        ?.takeIf { state != SourcePrefetchState.NotFound }
    val ready = state as? SourcePrefetchState.Ready ?: remembered
    var lastReady by remember { mutableStateOf<SourcePrefetchState.Ready?>(null) }
    if (ready != null) lastReady = ready
    val shown = ready ?: lastReady
    // A remembered link starts fully visible: animateFloatAsState starts at its first target.
    val alpha by animateFloatAsState(
        targetValue = if (ready != null && space > 0.dp) 1f else 0f,
        animationSpec = tween(if (ready != null) 450 else 150, delayMillis = if (ready != null) 250 else 0),
        label = "forkBadgesAlpha"
    )
    if (space <= 0.dp || shown == null) return
    Box(
        modifier = Modifier
            .height(space)
            .padding(top = BADGE_ROW_TOP, bottom = BADGE_ROW_BOTTOM)
            .graphicsLayer { this.alpha = alpha },
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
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
            val size = shown.fileSizeBytes?.takeIf { shown.showFileSizeBadge && it > 0 }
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

/** Round button styled like the hero's own: a spinner while searching, a bolt once ready. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PrefetchButton(ready: Boolean, modifier: Modifier) {
    IconButton(
        onClick = {},
        modifier = modifier
            .size(NuvioTheme.spacing.xxxl)
            .focusProperties { canFocus = false },
        colors = IconButtonDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            contentColor = NuvioTheme.colors.TextPrimary
        ),
        shape = IconButtonDefaults.shape(shape = CircleShape)
    ) {
        AnimatedContent(
            targetState = ready,
            transitionSpec = { (fadeIn(tween(250)) + scaleIn(tween(300), initialScale = 0.4f)) togetherWith fadeOut(tween(150)) },
            label = "prefetch_button"
        ) { isReady ->
            if (isReady) {
                Icon(
                    imageVector = Icons.Default.Bolt,
                    contentDescription = "Fonte pronta",
                    modifier = Modifier.size(NuvioTheme.spacing.xl)
                )
            } else {
                PrefetchSpinner()
            }
        }
    }
}

@Composable
private fun PrefetchSpinner() {
    val rotation by rememberInfiniteTransition(label = "prefetch_spinner").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
        label = "prefetch_rotation"
    )
    Canvas(modifier = Modifier.size(24.dp)) {
        val stroke = 3.dp.toPx()
        drawCircle(color = Color.White.copy(alpha = 0.25f), style = Stroke(width = stroke))
        drawArc(
            color = Color.White,
            startAngle = rotation,
            sweepAngle = 90f,
            useCenter = false,
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
    }
}
