package com.nuvio.tv.ui.screens.home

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
import com.nuvio.tv.ui.screens.detail.SourcePrefetchState
import com.nuvio.tv.ui.screens.detail.SourcePrefetchViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fork feature (sonnysini): the first Continue Watching titles are prepared on app start.
 *
 * Exactly what the detail page does (SourcePrefetchViewModel: search, autoplay pick, link and
 * tail prepared, backup sources checked), run for the first [MAX_ITEMS] entries of the row, from
 * the left, one at a time, checking two backup sources instead of four. A title is prepared
 * again only once its prepared link has expired.
 * Kept in its own file so upstream rebases stay simple.
 */
@Composable
fun ForkContinueWatchingPrewarm(items: List<ContinueWatchingItem>) {
    val targets = items.mapNotNull { it.forkPrewarmTarget() }.take(MAX_ITEMS)
    if (targets.isEmpty()) return
    val viewModel: ForkContinueWatchingPrewarmViewModel = hiltViewModel()
    LaunchedEffect(targets.map { it.videoId }) { viewModel.start(targets) }
}

data class ForkCwTarget(
    val type: String,
    val contentId: String,
    val videoId: String,
    val season: Int?,
    val episode: Int?
)

private fun ContinueWatchingItem.forkPrewarmTarget(): ForkCwTarget? = when (this) {
    is ContinueWatchingItem.InProgress -> ForkCwTarget(
        progress.contentType, progress.contentId, progress.videoId, progress.season, progress.episode
    )
    is ContinueWatchingItem.NextUp -> if (!info.hasAired) null else ForkCwTarget(
        info.contentType, info.contentId, info.videoId, info.season, info.episode
    )
}

@HiltViewModel
class ForkContinueWatchingPrewarmViewModel @Inject constructor(
    private val streamRepository: StreamRepository,
    private val addonRepository: AddonRepository,
    private val playerSettingsDataStore: PlayerSettingsDataStore,
    private val streamLinkCacheDataStore: StreamLinkCacheDataStore,
    private val bingeGroupCacheDataStore: BingeGroupCacheDataStore,
    private val streamBadgePresentation: StreamBadgePresentation,
    private val streamBadgeSettingsDataStore: StreamBadgeSettingsDataStore,
    private val serverStreams: ServerStreams
) : ViewModel() {

    private var job: Job? = null

    fun start(targets: List<ForkCwTarget>) {
        // The row can change while it loads: start over, prepared titles are skipped.
        job?.cancel()
        job = viewModelScope.launch {
            delay(START_DELAY_MS)
            for (t in targets) {
                val key = "${t.type.lowercase()}|${t.videoId}"
                val last = PreparedAt[key]
                if (last != null && SystemClock.elapsedRealtime() - last < REPREPARE_AFTER_MS) continue
                // The detail page's own prefetch, as if the title's page were open.
                val page = SourcePrefetchViewModel(
                    streamRepository, addonRepository, playerSettingsDataStore, streamLinkCacheDataStore,
                    bingeGroupCacheDataStore, streamBadgePresentation, streamBadgeSettingsDataStore, serverStreams
                )
                page.backupSources = BACKUP_SOURCES
                page.maxTailBytes = com.nuvio.tv.ui.screens.player.ForkLinkPrewarm.TAIL_BYTES
                page.withHead = false
                page.start(t.type, t.videoId, t.contentId, t.season, t.episode)
                val end = withTimeoutOrNull(TITLE_TIMEOUT_MS) {
                    page.state.first { it is SourcePrefetchState.Ready || it is SourcePrefetchState.NotFound }
                }
                android.util.Log.i("ForkPrewarm", "CW $key -> ${end?.javaClass?.simpleName ?: "timeout"}")
                if (end is SourcePrefetchState.Ready) PreparedAt[key] = SystemClock.elapsedRealtime()
            }
        }
    }
}

/** When each title was last prepared in this app session (process-wide, survives the home screen). */
private val PreparedAt = ConcurrentHashMap<String, Long>()

private const val MAX_ITEMS = 3
/** The prepared source plus two: the Italian audio check tries at most three files. */
private const val BACKUP_SOURCES = 2
private const val START_DELAY_MS = 1_000L
private const val TITLE_TIMEOUT_MS = 20_000L
/** Resolved links are trusted for 20 minutes in ForkLinkPrewarm. */
private const val REPREPARE_AFTER_MS = 18 * 60_000L
