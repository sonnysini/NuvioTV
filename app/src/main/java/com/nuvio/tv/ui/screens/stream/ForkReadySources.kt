package com.nuvio.tv.ui.screens.stream

import android.os.SystemClock
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.screens.player.ForkLinkPrewarm
import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory

/**
 * Fork (sonnysini): "⚡ Pronte" filter chip on the source list, shown like one more addon. It keeps
 * the sources whose link is already checked alive (the same ones with the "Pronta" pill), so picking
 * one starts at once. The detail page bolt opens the list with this chip already selected.
 */
internal object ForkReadySources {
    const val CHIP = "⚡ Pronte"

    // The bolt asks for the chip; the next source list opened within a few seconds takes the request.
    private const val REQUEST_TTL_MS = 5_000L
    @Volatile private var requestedAtMs = 0L

    fun requestOnNextOpen() {
        requestedAtMs = SystemClock.elapsedRealtime()
    }

    fun consumeOpenRequest(): Boolean {
        val at = requestedAtMs
        requestedAtMs = 0L
        return at > 0L && SystemClock.elapsedRealtime() - at <= REQUEST_TTL_MS
    }

    fun isReady(stream: Stream, readyUrls: Set<String> = ForkLinkPrewarm.readyUrls.value): Boolean {
        if (readyUrls.isEmpty()) return false
        val raw = stream.getStreamUrl()?.takeIf { it.isNotBlank() } ?: return false
        val url = runCatching {
            PlayerMediaSourceFactory.normalizePlaybackRequest(raw, stream.behaviorHints?.proxyHeaders?.request).url
        }.getOrNull() ?: return false
        return url in readyUrls && ForkLinkPrewarm.isReady(url)
    }

    /** [streams] for the chip [filter]: null = all, [CHIP] = ready ones, else one addon. */
    fun filter(streams: List<Stream>, filter: String?): List<Stream> = when (filter) {
        null -> streams
        CHIP -> {
            val ready = ForkLinkPrewarm.readyUrls.value
            streams.filter { isReady(it, ready) }
        }
        else -> streams.filter { it.addonGroupName == filter }
    }

    /** [addons] with the chip first when at least one of [streams] is ready. */
    fun withChip(addons: List<String>, streams: List<Stream>): List<String> {
        val plain = addons.filter { it != CHIP }
        val ready = ForkLinkPrewarm.readyUrls.value
        return if (streams.any { isReady(it, ready) }) listOf(CHIP) + plain else plain
    }
}
