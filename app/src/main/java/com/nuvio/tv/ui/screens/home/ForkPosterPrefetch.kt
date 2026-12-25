package com.nuvio.tv.ui.screens.home

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.AutoPlayPriority
import com.nuvio.tv.core.player.StreamAutoPlayPolicy
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.ui.components.posteroptions.ForkManualSearch
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ForkPosterPrefetchEntryPoint {
    fun streamRepository(): StreamRepository
    fun addonRepository(): AddonRepository
    fun playerSettingsDataStore(): PlayerSettingsDataStore
    fun bingeGroupCacheDataStore(): BingeGroupCacheDataStore
    fun serverStreams(): ServerStreams
}

/**
 * Fork (sonnysini): resting on a home poster for [DWELL_MS] starts the detail page's source
 * search for that title (movie, or the series episode to continue), level-gated: only level-1
 * sources are asked, lower levels only when level 1 has nothing the autoplay would take.
 * Search only: no link is opened, nothing reaches the debrid service. The detail page and the
 * stream screen share the search (same key), so opening the title finds it done.
 * Moving to another poster before it finishes drops it.
 */
object ForkPosterPrefetch {
    private const val TAG = "ForkPosterPrefetch"
    private const val DWELL_MS = 1_000L
    private const val SEARCH_TIMEOUT_MS = 30_000L

    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var focusedId: String? = null
    /** Search of the poster in focus while it runs, to drop it when the focus moves on. */
    private var running: Running? = null

    private data class Running(
        val type: String, val videoId: String, val season: Int?, val episode: Int?, val bingeGroup: String?
    )

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun onFocus(item: MetaPreview) {
        val context = appContext ?: return
        if (!AutoPlayPriority.isActive) return
        if (item.id == focusedId) return
        focusedId = item.id
        job?.cancel()
        dropRunning(context)
        job = scope.launch {
            delay(DWELL_MS)
            runCatching { prefetch(context, item) }
                .onFailure { if (it !is kotlinx.coroutines.CancellationException) Log.w(TAG, "failed ${item.id}: ${it.message}") }
        }
    }

    private fun dropRunning(context: Context) {
        val r = running ?: return
        running = null
        scope.launch {
            withContext(NonCancellable) {
                EntryPointAccessors.fromApplication(context, ForkPosterPrefetchEntryPoint::class.java)
                    .streamRepository().cancelStreamSearch(r.type, r.videoId, r.season, r.episode, r.bingeGroup)
            }
        }
    }

    private suspend fun prefetch(context: Context, item: MetaPreview) {
        val deps = EntryPointAccessors.fromApplication(context, ForkPosterPrefetchEntryPoint::class.java)
        val settings = deps.playerSettingsDataStore().playerSettings.first()
        // Same gate as the detail page prefetch.
        if (settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL) return
        if (settings.streamAutoPlayMode == StreamAutoPlayMode.REGEX_MATCH &&
            !StreamAutoPlayPolicy.isRegexSelectionConfigured(settings.streamAutoPlayRegex)
        ) return

        val t = ForkManualSearch.resolveTarget(context, item) ?: return
        val serverStreams = deps.serverStreams()
        val installedAddonOrder = if (serverStreams.isNativeRequest(t.videoId)) emptyList() else
            deps.addonRepository().getInstalledAddons().first().enabledAddons().map { it.displayName }
        val preferredServerNames = serverStreams.preferredSourceNames(t.type, t.videoId)
        // Part of the shared search key: must match the detail page and the stream screen.
        val bingeGroup = if (settings.streamAutoPlayPreferBingeGroupForNextEpisode &&
            settings.streamAutoPlayReuseBingeGroup
        ) deps.bingeGroupCacheDataStore().get(t.contentId) else null

        val startedAt = android.os.SystemClock.elapsedRealtime()
        Log.d(TAG, "START ${t.type} ${t.videoId}")
        running = Running(t.type, t.videoId, t.season, t.episode, bingeGroup)
        var streams = 0
        withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
            deps.streamRepository().getStreamsFromAllAddons(
                type = t.type,
                videoId = t.videoId,
                season = t.season,
                episode = t.episode,
                priorityBingeGroup = bingeGroup,
                contentId = t.contentId,
                forkGate = { groups ->
                    StreamAutoPlaySelector.selectAutoPlayStream(
                        streams = StreamAutoPlaySelector.orderAddonStreams(groups, installedAddonOrder, preferredServerNames)
                            .flatMap { it.streams },
                        mode = settings.streamAutoPlayMode,
                        regexPattern = settings.streamAutoPlayRegex,
                        source = settings.streamAutoPlaySource,
                        installedAddonNames = installedAddonOrder.toSet(),
                        selectedAddons = settings.streamAutoPlaySelectedAddons,
                        selectedPlugins = settings.streamAutoPlaySelectedPlugins,
                        preferredBingeGroup = bingeGroup,
                        preferBingeGroupInSelection = bingeGroup != null
                    ) != null
                }
            ).collect { result ->
                if (result is NetworkResult.Success) streams = result.data.sumOf { it.streams.size }
            }
        }
        running = null
        Log.d(TAG, "DONE ${t.videoId} streams=$streams in ${android.os.SystemClock.elapsedRealtime() - startedAt} ms")
    }
}
