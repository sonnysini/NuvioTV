package com.nuvio.tv.core.player

import android.util.Log
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.Stream

/**
 * Fork (sonnysini): the episode lists of the series seen in this session, so whoever picks a
 * source for an episode can get its [ForkEpisodeCard] from the episode id alone.
 *
 * Fed when a meta is cached and again after the detail screen adds TMDB episode titles; the
 * titles of both are kept, as names of the same episode. Holds the last [MAX_SERIES] series.
 */
object ForkEpisodeCards {
    private const val TAG = "ForkEpisodeCard"
    private const val MAX_SERIES = 40

    private class Series(val episodes: MutableMap<Pair<Int, Int>, ForkEpisodeCard.Episode>)

    private val series = object : LinkedHashMap<String, Series>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Series>?) = size > MAX_SERIES
    }
    private val seriesOfVideo = HashMap<String, String>()
    private val cards = HashMap<String, ForkEpisodeCard?>()

    fun remember(meta: Meta?) {
        meta ?: return
        val videos = meta.videos.filter { (it.season ?: 0) >= 1 && (it.episode ?: 0) >= 1 }
        if (videos.isEmpty()) return
        synchronized(this) {
            val entry = series.getOrPut(meta.id) { Series(HashMap()) }
            videos.forEach { video ->
                val key = video.season!! to video.episode!!
                val old = entry.episodes[key]
                val titles = ((old?.titles ?: emptyList()) + video.title).filter { it.isNotBlank() }.distinct()
                entry.episodes[key] = ForkEpisodeCard.Episode(
                    season = key.first,
                    episode = key.second,
                    titles = titles,
                    imdbSeason = video.imdbSeason ?: old?.imdbSeason,
                    imdbEpisode = video.imdbEpisode ?: old?.imdbEpisode
                )
                seriesOfVideo[video.id] = meta.id
            }
            // Titles may have changed: the cards of this series are built again when asked.
            cards.keys.removeAll { seriesOfVideo[it] == meta.id }
        }
    }

    /** The card of an episode, or null when its series was not seen (movies, unknown ids). */
    fun cardFor(videoId: String?, season: Int?, episode: Int?): ForkEpisodeCard? {
        if (videoId.isNullOrBlank() || season == null || episode == null) return null
        synchronized(this) {
            if (cards.containsKey(videoId)) return cards[videoId]
            val metaId = seriesOfVideo[videoId] ?: return null
            val episodes = series[metaId]?.episodes?.values?.toList() ?: return null
            val card = ForkEpisodeCard.build(episodes, season, episode, videoId)
            cards[videoId] = card
            return card
        }
    }

    /** The name a source is judged by: its file name first, the addon's text otherwise. */
    fun nameOf(stream: Stream): String? =
        stream.behaviorHints?.filename?.takeIf { it.isNotBlank() }
            ?: stream.title?.takeIf { it.isNotBlank() }
            ?: stream.description?.takeIf { it.isNotBlank() }
            ?: stream.name

    fun judge(card: ForkEpisodeCard?, stream: Stream): ForkEpisodeCard.Verdict? =
        card?.judge(nameOf(stream))

    /** [streams] without the ones whose name says they are another episode. */
    fun withoutOtherEpisodes(streams: List<Stream>, card: ForkEpisodeCard?): List<Stream> {
        card ?: return streams
        return streams.filter { card.judge(nameOf(it)).kind != ForkEpisodeCard.Kind.OTHER }
    }

    /**
     * [streams] with their verdicts, ordered inside the run of each source as autoplay picks:
     * confirmed first, then unclear, then the ones named as another episode. Source headers stay
     * where they are and each group keeps the addon's own order.
     */
    fun orderByEpisodeCard(streams: List<Stream>, card: ForkEpisodeCard?): List<Pair<Stream, ForkEpisodeCard.Verdict?>> {
        if (card == null) return streams.map { it to null }
        val judged = streams.map { it to card.judge(nameOf(it)) }
        return orderWithinRuns(
            judged,
            sameRun = { a, b -> a.first.addonName == b.first.addonName && a.first.pluginSourceName == b.first.pluginSourceName },
            rank = { rankOf(it.second.kind) }
        )
    }

    internal fun rankOf(kind: ForkEpisodeCard.Kind): Int = when (kind) {
        ForkEpisodeCard.Kind.CONFIRMED -> 0
        ForkEpisodeCard.Kind.UNCERTAIN -> 1
        ForkEpisodeCard.Kind.OTHER -> 2
    }

    /** Stable reorder by [rank] inside each run of consecutive items that [sameRun] keeps together. */
    internal fun <T> orderWithinRuns(items: List<T>, sameRun: (T, T) -> Boolean, rank: (T) -> Int): List<T> {
        val out = ArrayList<T>(items.size)
        var i = 0
        while (i < items.size) {
            var j = i + 1
            while (j < items.size && sameRun(items[i], items[j])) j++
            out += items.subList(i, j).sortedBy(rank) // sortedBy is stable
            i = j
        }
        return out
    }

    fun log(card: ForkEpisodeCard, stream: Stream, verdict: ForkEpisodeCard.Verdict) {
        runCatching {
            Log.i(TAG, "${verdict.kind} ${verdict.reason} S${card.target.season}E${card.target.episode} <- ${nameOf(stream)?.take(120)}")
        }
    }
}
