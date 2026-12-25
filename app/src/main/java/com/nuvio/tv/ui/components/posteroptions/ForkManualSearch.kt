package com.nuvio.tv.ui.components.posteroptions

import android.content.Context
import android.util.Log
import android.widget.Toast
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.repository.parseContentIds
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.isSeriesLikeType
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.navigation.Screen
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ForkManualSearchEntryPoint {
    fun metaRepository(): MetaRepository
    fun watchProgressRepository(): WatchProgressRepository
    fun tmdbService(): TmdbService
}

/**
 * Fork: "Ricerca manuale" in the poster long-press menu. Opens the source list (manual pick, no
 * autoplay) straight from a poster, without going through the detail screen. Movies open as is;
 * series open the episode to continue (in progress → same, completed → next, nothing → first).
 *
 * Routes are emitted on [routes] and navigated by MainActivity, so the poster menus need no
 * navigation callback of their own.
 */
object ForkManualSearch {
    private const val TAG = "ForkManualSearch"
    private const val META_TIMEOUT_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _routes = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val routes: SharedFlow<String> = _routes.asSharedFlow()
    private var job: Job? = null

    fun open(context: Context, item: MetaPreview) {
        val app = context.applicationContext
        job?.cancel()
        job = scope.launch {
            val route = try {
                resolveRoute(app, item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "resolve failed for ${item.id}: ${error.message}")
                null
            }
            if (route != null) {
                Log.d(TAG, "OPEN ${item.id} → $route")
                _routes.emit(route)
            } else {
                Toast.makeText(app, "Ricerca manuale non disponibile per questo titolo", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun resolveRoute(context: Context, item: MetaPreview): String? {
        val deps = EntryPointAccessors.fromApplication(context, ForkManualSearchEntryPoint::class.java)
        val isSeries = isSeriesLikeType(item.apiType)
        val contentId = canonicalId(deps.tmdbService(), item, isSeries)
        val contentType = if (item.apiType.equals("tv", ignoreCase = true)) "series" else item.apiType
        val year = Regex("(\\d{4})").find(item.releaseInfo.orEmpty())?.groupValues?.getOrNull(1)

        if (!isSeries) {
            return Screen.Stream.createRoute(
                videoId = contentId,
                contentType = contentType,
                title = item.name,
                poster = item.poster,
                backdrop = item.backdropUrl,
                logo = item.logo,
                year = year,
                contentId = contentId,
                contentName = item.name,
                manualSelection = true
            )
        }

        val metaType = if (item.apiType.equals("anime", ignoreCase = true)) "series" else contentType
        val meta = fetchMeta(deps.metaRepository(), metaType, contentId) ?: return null
        val episodes = meta.videos
            .filter { it.season != null && it.episode != null && it.available != false }
            .sortedWith(compareBy({ it.season }, { it.episode }))
        if (episodes.isEmpty()) return null
        val regular = episodes.filter { (it.season ?: 0) > 0 }.ifEmpty { episodes }

        val progress = runCatching {
            deps.watchProgressRepository().getAllEpisodeProgress(contentId).first()
        }.getOrDefault(emptyMap())
        val target = pickEpisode(regular, progress)

        return Screen.Stream.createRoute(
            videoId = target.id,
            contentType = contentType,
            title = meta.name.ifBlank { item.name },
            poster = item.poster ?: meta.poster,
            backdrop = item.backdropUrl ?: meta.background,
            logo = item.logo ?: meta.logo,
            season = target.season,
            episode = target.episode,
            episodeName = target.title,
            year = year,
            contentId = contentId,
            contentName = meta.name.ifBlank { item.name },
            runtime = target.runtime,
            manualSelection = true
        )
    }

    internal fun pickEpisode(
        episodes: List<Video>,
        progress: Map<Pair<Int, Int>, WatchProgress>
    ): Video {
        val latest = progress.values
            .filter { it.season != null && it.episode != null }
            .maxByOrNull { it.lastWatched }
            ?: return episodes.first()
        val index = episodes.indexOfFirst { it.season == latest.season && it.episode == latest.episode }
        if (index < 0) return episodes.first()
        return if (latest.isCompleted()) episodes.getOrNull(index + 1) ?: episodes[index] else episodes[index]
    }

    private suspend fun canonicalId(tmdb: TmdbService, item: MetaPreview, isSeries: Boolean): String {
        if (item.id.startsWith("tt")) return item.id
        val tmdbNumber = parseContentIds(item.id).tmdb ?: item.id.toIntOrNull() ?: return item.id
        val imdb = runCatching { tmdb.tmdbToImdb(tmdbNumber, if (isSeries) "tv" else "movie") }.getOrNull()
        return imdb?.takeIf { it.isNotBlank() } ?: item.id
    }

    private suspend fun fetchMeta(repo: MetaRepository, type: String, id: String): Meta? {
        repo.getCachedMeta(type, id)?.takeIf { it.videos.isNotEmpty() }?.let { return it }
        var meta: Meta? = null
        withTimeoutOrNull(META_TIMEOUT_MS) {
            repo.getMetaFromPrimaryAddon(type, id).collect { result ->
                if (result is NetworkResult.Success) meta = result.data
            }
        }
        return meta ?: repo.getCachedMeta(type, id)
    }
}
