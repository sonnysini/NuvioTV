package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.AutoPlayPriority
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Fork (sonnysini): level-gated source search.
 *
 * Only the level-1 addons are asked first. When their results hold something the autoplay
 * takes ([run]'s `accept`), the search ends there and nobody else is contacted. Otherwise
 * everything else is asked at once: the other levels, unranked addons, plugins, Usenet and servers
 * (the autoplay pick still follows the levels).
 *
 * Used by the detail page (and Continue Watching prewarm) and by autoplay from Play, so Play reuses
 * the detail page's search. Manual source lists keep the normal (all sources) search.
 */
internal object ForkGatedSearch {
    const val SEARCH_MODE = "forkGated"
    private const val TAG = "ForkGate"

    fun run(
        addons: List<Addon>,
        accept: (List<AddonStreams>) -> Boolean,
        step: (addons: List<Addon>, includeOthers: Boolean) -> Flow<NetworkResult<List<AddonStreams>>>
    ): Flow<NetworkResult<List<AddonStreams>>> = flow {
        emit(NetworkResult.Loading)
        val byLevel = addons.groupBy { AutoPlayPriority.levelOf(it.displayName) }
        val ranked = byLevel.keys.filter { it in 1..AutoPlayPriority.MAX_LEVEL }.sorted().take(1)
        val done = mutableListOf<AddonStreams>()
        var lastError: String? = null

        for (level in ranked) {
            val levelAddons = byLevel.getValue(level)
            var stepResult = emptyList<AddonStreams>()
            step(levelAddons, false).collect { result ->
                when (result) {
                    is NetworkResult.Success -> {
                        stepResult = result.data
                        emit(NetworkResult.Success(done + stepResult))
                    }
                    is NetworkResult.Error -> lastError = result.message
                    NetworkResult.Loading -> Unit
                }
            }
            done += stepResult
            val accepted = runCatching { accept(done.toList()) }.getOrDefault(false)
            Log.d(
                TAG,
                "L$level ${levelAddons.joinToString { it.displayName }} → " +
                    "${stepResult.sumOf { it.streams.size }} streams, accepted=$accepted"
            )
            if (accepted) {
                emit(NetworkResult.Success(done.toList()))
                return@flow
            }
        }

        val rest = addons.filter { AutoPlayPriority.levelOf(it.displayName) !in ranked }
        Log.d(TAG, "no level accepted → rest: ${rest.joinToString { it.displayName }} + plugins/usenet/servers")
        var restResult = emptyList<AddonStreams>()
        step(rest, true).collect { result ->
            when (result) {
                is NetworkResult.Success -> {
                    restResult = result.data
                    emit(NetworkResult.Success(done + restResult))
                }
                is NetworkResult.Error -> lastError = result.message
                NetworkResult.Loading -> Unit
            }
        }
        val all = done + restResult
        val error = lastError
        if (all.isEmpty() && error != null) emit(NetworkResult.Error(error))
        else emit(NetworkResult.Success(all))
    }
}
