package com.nuvio.tv.ui.screens.home

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.streams.StreamBadgePresentation
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.data.local.StreamLinkCacheDataStore
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.ui.components.posteroptions.ForkManualSearch
import com.nuvio.tv.ui.screens.detail.ForkPrefetchMemory
import com.nuvio.tv.ui.screens.detail.SourcePrefetchState
import com.nuvio.tv.ui.screens.detail.SourcePrefetchViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fork feature (sonnysini): a movie poster that expands on the home (the focused poster grows
 * after the "expand delay", 3 s by default) gets the detail page's prefetch, as if its page were
 * open: search, autoplay pick, link resolved, index and head kept in memory. Opening the page
 * then shows the bolt at once and Play starts from memory.
 *
 * Movies only for now. One title at a time: a newer expanded poster stops the one still
 * searching (the finished ones stay prepared, within ForkLinkPrewarm's memory budget, oldest
 * first out). No backup sources from the home (the detail page checks them), and at least
 * [HOME_MIN_GAP_MS] between two starts so the addon and the debrid service are not hammered while
 * browsing. Kept in its own file so upstream rebases stay simple.
 */
@Composable
internal fun ForkHomeExpandPrewarm(expanded: ModernPayload?) {
    val catalog = expanded as? ModernPayload.Catalog
    val viewModel: ForkHomeExpandPrewarmViewModel = hiltViewModel()
    LaunchedEffect(catalog?.focusKey) {
        if (catalog != null) viewModel.onExpanded(catalog.itemId, catalog.itemType)
    }
}

@HiltViewModel
class ForkHomeExpandPrewarmViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val streamRepository: StreamRepository,
    private val addonRepository: AddonRepository,
    private val playerSettingsDataStore: PlayerSettingsDataStore,
    private val streamLinkCacheDataStore: StreamLinkCacheDataStore,
    private val bingeGroupCacheDataStore: BingeGroupCacheDataStore,
    private val streamBadgePresentation: StreamBadgePresentation,
    private val streamBadgeSettingsDataStore: StreamBadgeSettingsDataStore,
    private val serverStreams: ServerStreams
) : ViewModel() {

    // The detail page's own prefetch, one for every title in turn.
    private var page: SourcePrefetchViewModel? = null
    private var job: Job? = null

    private fun page(): SourcePrefetchViewModel = page ?: SourcePrefetchViewModel(
        streamRepository, addonRepository, playerSettingsDataStore, streamLinkCacheDataStore,
        bingeGroupCacheDataStore, streamBadgePresentation, streamBadgeSettingsDataStore, serverStreams
    ).also {
        it.backupSources = 0
        page = it
    }

    fun onExpanded(itemId: String, itemType: String) {
        // Movies only; the loading rows' shimmer posters have fake ids.
        if (!itemType.equals("movie", ignoreCase = true) || itemId.startsWith("__placeholder")) return
        // Only the last expanded poster waits for its turn.
        job?.cancel()
        job = viewModelScope.launch {
            val wait = lastHomeStartAt + HOME_MIN_GAP_MS - SystemClock.elapsedRealtime()
            if (lastHomeStartAt > 0 && wait > 0) delay(wait)
            val id = ForkManualSearch.canonicalId(context, itemId, isSeries = false)
            // The detail page and the stream screen search movies by their IMDb id.
            if (!id.startsWith("tt")) return@launch
            val key = ForkPrefetchMemory.key("movie", id)
            if (ForkPrefetchMemory.stillPrepared(key)) {
                android.util.Log.i("ForkPrewarm", "HOME $key already prepared")
                return@launch
            }
            val tried = HomeTriedAt[key]
            if (tried != null && SystemClock.elapsedRealtime() - tried < HOME_RETRY_AFTER_MS) return@launch
            lastHomeStartAt = SystemClock.elapsedRealtime()
            android.util.Log.i("ForkPrewarm", "HOME $key start")
            val prefetch = page()
            // The previous title stops if it is still searching; a prepared one stays prepared.
            prefetch.stop()
            prefetch.start("movie", id, id, null, null)
            val end = withTimeoutOrNull(HOME_TITLE_TIMEOUT_MS) {
                prefetch.state.first { it is SourcePrefetchState.Ready || it is SourcePrefetchState.NotFound }
            }
            android.util.Log.i("ForkPrewarm", "HOME $key -> ${end?.javaClass?.simpleName ?: "still running"}")
            if (end != null) HomeTriedAt[key] = SystemClock.elapsedRealtime()
        }
    }

    override fun onCleared() {
        page?.stop()
        super.onCleared()
    }
}

/** When each title last finished its home prefetch (process-wide, survives the home screen). */
private val HomeTriedAt = ConcurrentHashMap<String, Long>()

@Volatile private var lastHomeStartAt = 0L

/** Two home prefetches start at least this far apart: the previous one has time to finish. */
private const val HOME_MIN_GAP_MS = 8_000L
/** A title finished without a prepared link (none found, not prewarmable...) is not searched again before this. */
private const val HOME_RETRY_AFTER_MS = 15 * 60_000L
private const val HOME_TITLE_TIMEOUT_MS = 30_000L
