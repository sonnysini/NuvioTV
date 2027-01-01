package com.nuvio.tv.core.player

import java.text.Normalizer

/**
 * Fork (sonnysini): the "identity card" of the episode being played, used to tell whether a
 * source is that episode, is unclear, or is clearly a different one.
 *
 * Anime releases number seasons in different ways (TMDB, IMDb, one release group's own scheme,
 * numbers counted from the first episode), so the numbers a file carries can name a different
 * episode than the one asked for. The card keeps every name the episode goes by: its season and
 * episode in the meta numbering and in the IMDb one, its number counted from the start of the
 * series, the episode number inside its Kitsu entry, and its titles. A source is judged from its
 * file name:
 * - [Kind.CONFIRMED]: its episode title or its numbers match the card.
 * - [Kind.OTHER]: its episode title, or its season and episode, belong to another episode of the
 *   same series. Autoplay never starts it.
 * - [Kind.UNCERTAIN]: nothing decides, e.g. "- 13" with no season on a second season.
 *
 * A number alone never makes a source [Kind.OTHER] unless that number names another episode of the
 * meta: "S02E30" is episode 30 counted from the start, not a wrong episode.
 *
 * Plain Kotlin on purpose: no Android types, so it can be tested on its own.
 */
class ForkEpisodeCard(
    val target: Episode,
    private val others: List<Episode>,
    /** Position of the target among all regular episodes, counted from 1. */
    val absolute: Int?,
    /** Episode number inside the Kitsu entry (`kitsu:<id>:<ep>`), when the id says it. */
    val arcEpisode: Int?
) {
    data class Episode(
        val season: Int,
        val episode: Int,
        val titles: List<String>,
        val imdbSeason: Int? = null,
        val imdbEpisode: Int? = null
    )

    enum class Kind { CONFIRMED, UNCERTAIN, OTHER }

    data class Verdict(
        val kind: Kind,
        /** Short reason for logs and for the grey line in the source list. */
        val reason: String,
        /** For [Kind.OTHER], the episode the source is. */
        val otherSeason: Int? = null,
        val otherEpisode: Int? = null
    )

    private val targetTitles = target.titles.flatMap(::titleVariants).distinct()
    private val otherTitles = others.map { it to it.titles.flatMap(::titleVariants).distinct() }
    private val otherByNumber: Map<Pair<Int, Int>, Episode> = buildMap {
        others.forEach { other ->
            put(other.season to other.episode, other)
            val s = other.imdbSeason
            val e = other.imdbEpisode
            if (s != null && e != null) putIfAbsent(s to e, other)
        }
    }
    private fun matchesTargetNumber(season: Int, episode: Int): Boolean =
        (season == target.season && episode == target.episode) ||
            (season == target.imdbSeason && episode == target.imdbEpisode)

    private fun isTargetSeason(season: Int): Boolean =
        season == target.season || season == target.imdbSeason

    fun judge(rawText: String?): Verdict {
        // "Show_S03E07_Title": underscores separate words like spaces do.
        // Some names carry HTML entities, even broken ones ("&-#40;" for "(").
        val text = rawText
            ?.replace(HTML_ENTITY) { m -> m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: " " }
            ?.replace('_', ' ')
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) return Verdict(Kind.UNCERTAIN, "nessun nome")
        val numbers = parseNumbers(text)
        val numberIsTarget = numbers.seasonEpisode?.let { (s, e) -> matchesTargetNumber(s, e) } == true

        // 1. An episode title in the name is the strongest sign. When the numbers already say the
        // target, only a near-identical title of another episode overrules them.
        val titlePart = titlePart(text)
        if (titlePart != null) {
            val toTarget = targetTitles.maxOfOrNull { similarity(titlePart, it) } ?: 0.0
            if (toTarget >= TITLE_MATCH) return Verdict(Kind.CONFIRMED, "titolo")
            val best = otherTitles
                .map { (ep, titles) -> ep to (titles.maxOfOrNull { similarity(titlePart, it) } ?: 0.0) }
                .maxByOrNull { it.second }
            val needed = if (numberIsTarget) TITLE_OVERRULE else TITLE_MATCH
            if (best != null && best.second >= needed && best.second >= toTarget + TITLE_MARGIN) {
                return other(best.first, "titolo di ${label(best.first)}")
            }
        }

        // 2. An explicit season and episode.
        numbers.seasonEpisode?.let { (s, e) ->
            if (numberIsTarget) return Verdict(Kind.CONFIRMED, "S${s}E$e")
            // "S02E30" counted from the first episode, when no other episode has that number.
            if (absolute != null && e == absolute && otherByNumber[s to e] == null) {
                return Verdict(Kind.CONFIRMED, "assoluto $e")
            }
            if (e == arcEpisode || e == target.episode || e == target.imdbEpisode) {
                return Verdict(Kind.UNCERTAIN, "S${s}E$e: numerazione diversa?")
            }
            otherByNumber[s to e]?.let { return other(it, "è la ${label(it)}") }
            return Verdict(Kind.UNCERTAIN, "S${s}E$e sconosciuto")
        }

        // 3. A season written in the name ("2nd Season - 23", "Kaguya 3 - 12") with an episode number.
        val marker = numbers.seasonMarker
        val number = numbers.episodeOnly
        if (marker != null && number != null) {
            if (isTargetSeason(marker) &&
                (number == target.episode || number == target.imdbEpisode || number == arcEpisode || number == absolute)
            ) return Verdict(Kind.CONFIRMED, "stagione $marker ep $number")
            if (!isTargetSeason(marker)) {
                otherByNumber[marker to number]?.let { return other(it, "è la ${label(it)}") }
            }
            return Verdict(Kind.UNCERTAIN, "stagione $marker ep $number")
        }

        // 4. A whole season or a batch.
        if (numbers.pack) {
            if (marker != null && isTargetSeason(marker)) return Verdict(Kind.CONFIRMED, "pacchetto stagione $marker")
            numbers.range?.let { (from, to) ->
                val inRange = listOfNotNull(target.episode, target.imdbEpisode, arcEpisode, absolute).any { it in from..to }
                if (inRange && (marker == null || isTargetSeason(marker))) return Verdict(Kind.CONFIRMED, "pacchetto $from-$to")
            }
            return Verdict(Kind.UNCERTAIN, "pacchetto")
        }
        if (marker != null && number == null) {
            return if (isTargetSeason(marker)) Verdict(Kind.CONFIRMED, "stagione $marker")
            else Verdict(Kind.UNCERTAIN, "stagione $marker")
        }

        // 5. An episode number with no season ("- 13", "E18", "Episode 23").
        if (number != null) {
            if (absolute != null && number == absolute) return Verdict(Kind.CONFIRMED, "assoluto $number")
            if (number == target.episode && target.season <= 1) return Verdict(Kind.CONFIRMED, "ep $number")
            if (number == target.episode || number == arcEpisode || number == target.imdbEpisode) {
                return Verdict(Kind.UNCERTAIN, "ep $number senza stagione")
            }
            return Verdict(Kind.UNCERTAIN, "ep $number")
        }
        return Verdict(Kind.UNCERTAIN, "nessun numero")
    }

    private fun other(ep: Episode, reason: String) =
        Verdict(Kind.OTHER, reason, otherSeason = ep.season, otherEpisode = ep.episode)

    private fun label(ep: Episode) = "${ep.season}x%02d".format(ep.episode)

    internal data class Numbers(
        val seasonEpisode: Pair<Int, Int>?,
        val seasonMarker: Int?,
        val episodeOnly: Int?,
        val pack: Boolean,
        val range: Pair<Int, Int>?
    )

    companion object {
        private const val TITLE_MATCH = 0.8
        private const val TITLE_OVERRULE = 0.92
        private val HTML_ENTITY = Regex("&-?#(\\d{2,4});")
        private const val TITLE_MARGIN = 0.1
        private const val MIN_TITLE_CHARS = 6

        /**
         * Builds the card from the meta episode list. [videoId] is the id streams are asked for
         * (`kitsu:44081:5`, `tt…:3:5`); only its trailing number is read, as the Kitsu episode.
         */
        fun build(episodes: List<Episode>, season: Int, episode: Int, videoId: String?): ForkEpisodeCard? {
            val regular = episodes.filter { it.season >= 1 && it.episode >= 1 }
                .distinctBy { it.season to it.episode }
                .sortedWith(compareBy({ it.season }, { it.episode }))
            val index = regular.indexOfFirst { it.season == season && it.episode == episode }
            if (index < 0) return null
            val arcEpisode = videoId
                ?.takeIf { it.startsWith("kitsu:", ignoreCase = true) }
                ?.substringAfterLast(':')
                ?.toIntOrNull()
            return ForkEpisodeCard(
                target = regular[index],
                others = regular.filterIndexed { i, _ -> i != index },
                absolute = index + 1,
                arcEpisode = arcEpisode
            )
        }

        internal fun normalize(value: String): String {
            val ascii = Normalizer.normalize(value, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")
            return ascii.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        }

        /** "Title a.k.a. Other title" in the meta is two names of one episode. */
        internal fun titleVariants(title: String): List<String> =
            title.split(Regex("\\s+a\\.k\\.a\\.\\s+", RegexOption.IGNORE_CASE))
                .map(::normalize)
                .filter { it.length >= MIN_TITLE_CHARS && !GENERIC_TITLE.matches(it) }

        private val GENERIC_TITLE = Regex("^(episodio|episode|ep)\\s*\\d+$")

        private val STOP = Regex(
            "\\b(ita|italian|jap|jpn|japanese|eng|english|multi|multisub|msubs|sub|subs|vostfr|1080p|720p|480p|2160p|4k|web|webdl|webrip|web dl|bdrip|bdmux|dlmux|bluray|hdtv|amzn|cr|dsnp|nf|hmax|x264|x265|h264|h265|hevc|av1|avc|aac|ac3|eac3|flac|opus|ddp2|ddp|dts|by|mkv|mp4|dual|audio|bd|10bit|hybrid|uncensored)\\b"
        )
        private val AFTER_SE = Regex(
            "(?:\\bs\\d{1,2}[ ._-]?e(?:p)?\\d{1,4}\\b|\\b\\d{1,2}x\\d{1,3}\\b)(?:\\s*\\(\\d{1,4}\\))?[\\s._-]*(.*)",
            RegexOption.IGNORE_CASE
        )
        private val AFTER_EPISODE_WORD = Regex(
            "\\b(?:episode|episodio|ep)[ ._-]?\\d{1,4}\\s*[-–.]\\s*(.*)",
            RegexOption.IGNORE_CASE
        )

        /** The words after the episode number, up to the first quality or language tag. */
        internal fun titlePart(text: String): String? {
            val raw = AFTER_SE.find(text)?.groupValues?.get(1)
                ?: AFTER_EPISODE_WORD.find(text)?.groupValues?.get(1)
                ?: return null
            val cut = raw.substringBefore('[').substringBefore('(').substringBefore('{')
            val words = STOP.split(normalize(cut)).first().trim()
            return words.takeIf { it.length >= MIN_TITLE_CHARS }
        }

        private val SE = Regex("\\bs(\\d{1,2})[ ._-]?e(?:p)?(\\d{1,4})(?:[ ._-]?-[ ._-]?(?:e)?(\\d{1,4}))?\\b", RegexOption.IGNORE_CASE)
        private val NX = Regex("(?<![\\dx])(\\d{1,2})x(\\d{1,3})\\b")
        private val SEASON_WORDS = listOf(
            Regex("\\b(\\d{1,2})(?:st|nd|rd|th)[ ._-]+season\\b", RegexOption.IGNORE_CASE),
            Regex("\\bseason[ ._-]*(\\d{1,2})\\b", RegexOption.IGNORE_CASE),
            Regex("\\bstagione[ ._-]*(\\d{1,2})\\b", RegexOption.IGNORE_CASE),
            Regex("\\bs(\\d{1,2})(?![\\d]|[ ._-]?e\\d)\\b", RegexOption.IGNORE_CASE),
            // "Kaguya 3 - 12": a single digit right after a word and right before " - <number>".
            Regex("[a-z]\\s([2-9])\\s+-\\s+\\d{1,4}\\b", RegexOption.IGNORE_CASE)
        )
        private val EPISODE_WORD = Regex("\\b(?:episode|episodio|ep|e)[ ._-]?(\\d{1,4})\\b", RegexOption.IGNORE_CASE)
        private val DASH_NUMBER = Regex("\\s-\\s(\\d{1,4})(?:v\\d)?(?=[\\s\\[(.]|$)")
        private val RANGE = Regex("(?<![\\d.])(\\d{1,4})\\s?~\\s?(\\d{1,4})(?![\\d])")
        private val PACK_WORDS = Regex("\\b(batch|complete|completa|integrale|index)\\b", RegexOption.IGNORE_CASE)

        internal fun parseNumbers(text: String): Numbers {
            val se = SE.find(text)
            val nx = NX.find(text)
            var seasonEpisode: Pair<Int, Int>? = null
            var range: Pair<Int, Int>? = null
            if (se != null) {
                val s = se.groupValues[1].toInt()
                val e = se.groupValues[2].toInt()
                val to = se.groupValues[3].toIntOrNull()
                if (to != null && to > e) range = e to to else seasonEpisode = s to e
            } else if (nx != null) {
                seasonEpisode = nx.groupValues[1].toInt() to nx.groupValues[2].toInt()
            }
            val marker = SEASON_WORDS.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1)?.toIntOrNull() }
                ?: se?.takeIf { range != null }?.groupValues?.get(1)?.toIntOrNull()
            RANGE.find(text)?.let { range = it.groupValues[1].toInt() to it.groupValues[2].toInt() }
            val episodeOnly = if (seasonEpisode != null) null else {
                DASH_NUMBER.findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                    ?: EPISODE_WORD.find(text)?.groupValues?.get(1)?.toIntOrNull()
            }
            val pack = range != null || PACK_WORDS.containsMatchIn(text) ||
                (seasonEpisode == null && episodeOnly == null && marker != null)
            return Numbers(seasonEpisode, marker, if (range != null) null else episodeOnly, pack, range)
        }

        /** Similarity of two normalized strings, 0..1; a long title contained in the other counts as 1. */
        internal fun similarity(a: String, b: String): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            // "encounter" and "encounter 2" are two episodes, not one title written twice.
            if (a != b && a.replace(DIGITS, "").trim() == b.replace(DIGITS, "").trim()) return 0.5
            if (b.length >= 8 && a.contains(b)) return 1.0
            if (a.length >= 8 && b.contains(a)) return 1.0
            val d = levenshtein(a, b)
            return 1.0 - d.toDouble() / maxOf(a.length, b.length)
        }

        private val DIGITS = Regex("\\s*\\d+\\s*")

        private fun levenshtein(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            var cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                }
                val t = prev; prev = cur; cur = t
            }
            return prev[b.length]
        }
    }
}
