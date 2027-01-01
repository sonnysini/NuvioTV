package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.ForkEpisodeCards
import android.util.Log
import com.nuvio.tv.core.player.FilenameEpisodeMatcher
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.scraperIdFromPluginBingeGroup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fork (sonnysini): the link of the next episode is prepared like the detail page does.
 *
 * Upstream's "Preload next episode sources" only runs the source search before the next episode
 * card appears. Once it has finished, the source [playNextEpisode] is going to pick is resolved
 * and its tail (Matroska index) prefetched through [ForkLinkPrewarm], so the next episode opens
 * like one started from the prepared pill. A wrong guess only costs one resolved link: the
 * player opens whatever upstream picks, prepared or not.
 *
 * The pick mirrors playNextEpisode's order (binge group + filename, filename, autoplay rules) on
 * the same search results. Kept in its own file so upstream rebases stay simple.
 */
internal suspend fun PlayerRuntimeController.forkPrewarmNextEpisode(
    nextVideo: Video,
    data: List<AddonStreams>?
) {
    if (data.isNullOrEmpty()) return
    val stream = runCatching { forkGuessNextEpisodeStream(nextVideo, data) }
        .onFailure { Log.w(TAG, "next episode pick failed: ${it.javaClass.simpleName}") }
        .getOrNull() ?: return
    val url = stream.getStreamUrl()?.takeIf { it.isNotBlank() } ?: return
    val placeholder = withTimeoutOrNull(PREWARM_TIMEOUT_MS) {
        ForkLinkPrewarm.prewarm(url, stream.behaviorHints?.proxyHeaders?.request)
    }
    Log.i(
        TAG,
        "NEXT S${nextVideo.season}E${nextVideo.episode} ${stream.addonName} prepared dead=$placeholder"
    )
}

private suspend fun PlayerRuntimeController.forkGuessNextEpisodeStream(
    nextVideo: Video,
    data: List<AddonStreams>
): Stream? {
    val type = contentType ?: return null
    val settings = if (hasObservedPlayerSettings) {
        currentPlayerSettingsForReport
    } else {
        playerSettingsDataStore.playerSettings.first()
    }
    // Same gates as playNextEpisode: manual mode without next episode autoplay opens the picker.
    val autoInManual = settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL &&
        (settings.streamAutoPlayNextEpisodeEnabled || settings.streamAutoPlayPreferBingeGroupForNextEpisode)
    if (settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL && !autoInManual) return null
    val bingeGroupOnlyManual = autoInManual &&
        (!settings.streamAutoPlayNextEpisodeEnabled || !settings.streamAutoPlayNextEpisodeFallbackEnabled) &&
        settings.streamAutoPlayPreferBingeGroupForNextEpisode

    val installedAddons = streamAddonsFor(nextVideo.id)
    val ordered = StreamAutoPlaySelector.orderAddonStreams(
        data.forkWithoutAddonsWhenContinuingPlugin(currentStreamBingeGroup),
        streamSourceOrder(installedAddons),
        serverStreams.preferredSourceNames(type, nextVideo.id)
    )
    // Fork (sonnysini): sources named as another episode are left out, see ForkEpisodeCard.
    val episodeCard = ForkEpisodeCards.cardFor(nextVideo.id, nextVideo.season, nextVideo.episode)
    val allStreams = ForkEpisodeCards.withoutOtherEpisodes(ordered.flatMap { it.streams }, episodeCard)
    if (allStreams.isEmpty()) return null

    val nextFilename = FilenameEpisodeMatcher.buildNextFilename(
        filename = currentFilename.orEmpty(),
        currentSeason = _uiState.value.currentSeason,
        currentEpisode = _uiState.value.currentEpisode ?: 0,
        nextSeason = nextVideo.season,
        nextEpisode = nextVideo.episode ?: 0
    ) ?: currentFilename?.takeIf { it.isNotBlank() }
    val sameRelease = nextFilename?.let { name ->
        allStreams.filter { !it.isExternal() && FilenameEpisodeMatcher.matches(it.behaviorHints?.filename, name) }
    }.orEmpty()

    // 1. Binge group + filename, the most precise match.
    val bingeGroup = currentStreamBingeGroup
    if (settings.streamAutoPlayPreferBingeGroupForNextEpisode && !bingeGroup.isNullOrBlank()) {
        StreamAutoPlaySelector.selectEarlyBingeGroupMatch(sameRelease, bingeGroup)?.let { return it }
    }
    // 2. Same release, any binge group.
    sameRelease.firstOrNull()?.let { return it }
    // 3. The autoplay rules.
    return StreamAutoPlaySelector.selectAutoPlayStream(
        streams = allStreams,
        mode = if (autoInManual) StreamAutoPlayMode.FIRST_STREAM else settings.streamAutoPlayMode,
        regexPattern = if (autoInManual) "" else settings.streamAutoPlayRegex,
        source = if (autoInManual) StreamAutoPlaySource.ALL_SOURCES else settings.streamAutoPlaySource,
        installedAddonNames = installedAddons.map { it.displayName }.toSet(),
        selectedAddons = if (autoInManual) emptySet() else settings.streamAutoPlaySelectedAddons,
        selectedPlugins = if (autoInManual) emptySet() else settings.streamAutoPlaySelectedPlugins,
        preferredBingeGroup = bingeGroup.takeIf { settings.streamAutoPlayPreferBingeGroupForNextEpisode },
        preferBingeGroupInSelection = settings.streamAutoPlayPreferBingeGroupForNextEpisode,
        bingeGroupOnly = bingeGroupOnlyManual,
        episodeCard = episodeCard
    )
}

/** Copy of upstream's private helper in PlayerRuntimeControllerStreams.kt. */
private fun List<AddonStreams>.forkWithoutAddonsWhenContinuingPlugin(bingeGroup: String?): List<AddonStreams> {
    if (scraperIdFromPluginBingeGroup(bingeGroup) == null) return this
    return mapNotNull { group ->
        val streams = group.streams.filter { scraperIdFromPluginBingeGroup(it.behaviorHints?.bingeGroup) != null }
        if (streams.isEmpty()) null else group.copy(streams = streams)
    }
}

private const val TAG = "ForkPrewarm"
private const val PREWARM_TIMEOUT_MS = 15_000L
