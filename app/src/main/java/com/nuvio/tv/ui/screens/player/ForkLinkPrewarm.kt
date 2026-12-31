package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.nuvio.tv.core.player.ForkDeadLinks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Fork: resolves a stream link before playback starts.
 *
 * Addon links (AIOStreams, Comet, ...) usually redirect to the debrid CDN, and the first open pays
 * for the whole resolution (1.5-2.5 s on a Fire TV). The detail page calls [prewarm] once the
 * autoplay source is known: the redirect is followed in the background, the resolved url is kept
 * and the TLS connection stays in the shared playback pool. The player then opens the resolved url
 * straight away through [ForkPrewarmedDataSource]; if that fails it falls back to the original link.
 */
internal object ForkLinkPrewarm {
    private const val TAG = "ForkPrewarm"
    private const val TTL_MS = 20 * 60_000L
    /** Resolved / alive / prepared links remembered; a full list drops its oldest link, never all of them. */
    private const val MAX_ENTRIES = 200
    /**
     * Blind tail, kept when the header does not tell where the index starts: covers the Matroska Cues
     * of big remuxes (seen up to 3.6 MB) and an MP4 moov at the end. Also the ceiling for Continue Watching
     * and the next episode.
     */
    internal const val TAIL_BYTES = 6 * 1024 * 1024
    /** Detail page: up to this much when the file header says the index is bigger (seen 18.7 MB, an MP4 moov 25 MB). */
    internal const val MAX_TAIL_BYTES = 32 * 1024 * 1024
    /**
     * All kept tails and heads together (large Java heap, 384 MB on the Fire): the oldest title goes first, never
     * the playing one. A film keeps ~2.4 MB (index ~1.4 MB + 1 MB head), an episode ~1.2 MB, an anime episode with
     * fonts inside up to 12 MB ([MAX_HEAD_BYTES]): four of those and still about 8 films.
     */
    private const val MAX_KEPT_BYTES = 64L * 1024 * 1024
    // First bytes read with the redirect check: enough for the EBML header + SeekHead.
    private const val HEAD_BYTES = 64 * 1024
    private const val ERROR_RETRY_MS = 1_000L
    private const val MIN_TAIL_FILE_BYTES = 64L * 1024 * 1024
    /** Only a safety bound: the memory budget [MAX_KEPT_BYTES] decides how many titles stay prepared. */
    private const val MAX_TAILS = 64
    /**
     * The start of the file: the header the player reads before the index (seen 7 KB to 823 KB) and
     * the first bytes after it. 1 MB more on a warm connection: the detail page is not slower.
     */
    internal const val HEAD_KEEP_BYTES = 1024 * 1024
    /**
     * Ceiling for a head that grows past [HEAD_KEEP_BYTES]: Matroska files with the subtitle fonts attached before
     * the first Cluster (7 anime episodes out of 21, up to 10.8 MB; one of 27 MB stays at 1 MB).
     */
    internal const val MAX_HEAD_BYTES = 12 * 1024 * 1024
    /** Read past the attachments: the small elements after them and the start of the first Cluster. */
    private const val HEAD_MARGIN_BYTES = 256 * 1024
    /** MP4 padding boxes stepped over to find the media data (one 16-byte request each). */
    private const val MP4_BOX_HOPS = 3

    private data class Entry(val resolvedUrl: String, val atMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val tails = ConcurrentHashMap<String, TailBuffer>()

    // Links checked alive (prewarmed or opened), for the "Pronta" pill on the source lists.
    private val readyAt = ConcurrentHashMap<String, Long>()
    private val _readyUrls = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    val readyUrls: kotlinx.coroutines.flow.StateFlow<Set<String>> = _readyUrls

    private fun publishReady() {
        _readyUrls.value = readyAt.keys.toSet()
    }

    fun markReady(url: String) {
        readyAt.remove(url)
        readyAt.forkDropOldest(MAX_ENTRIES) { it }
        readyAt[url] = SystemClock.elapsedRealtime()
        publishReady()
    }

    /** True while [url] (normalized) is known alive: 20 minutes, or as long as its tail is kept. */
    fun isReady(url: String): Boolean {
        val at = readyAt[url] ?: return false
        return tails.containsKey(url) || SystemClock.elapsedRealtime() - at <= TTL_MS
    }

    fun tailFor(url: String): TailBuffer? = tails[url]

    // Link as given by the addon -> normalized url, for links whose tail got kept.
    private val preparedLinks = ConcurrentHashMap<String, String>()

    /**
     * True while [rawUrl] (the addon link) still has its prefetched tail in memory: the detail page
     * shows a remembered bolt only then, not for a link whose memory went to other titles.
     */
    fun isPrepared(rawUrl: String?): Boolean =
        rawUrl != null && preparedLinks[rawUrl]?.let { tails.containsKey(it) } == true

    // Heads live as long as their tail, inside the same memory budget; the playing one is never dropped.
    private val heads = ConcurrentHashMap<String, HeadBuffer>()

    fun headFor(url: String): HeadBuffer? = heads[url]

    private fun keepHead(url: String, head: HeadBuffer) {
        heads.keys.filter { it != url && it != playingUrl && !tails.containsKey(it) }.forEach { heads.remove(it) }
        heads.remove(url)
        makeRoom(head.size.toLong(), keep = url, newTail = false)
        heads[url] = head
    }

    // The url the player opened last: its tail stays while the next episode gets prepared.
    @Volatile private var playingUrl: String? = null

    fun markPlaying(url: String) {
        playingUrl = url
    }

    // Oldest title first: a full memory drops only the oldest ones, never the playing one.
    private val tailOrder = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private fun keptBytes(): Long =
        tails.values.sumOf { it.size.toLong() } + heads.values.sumOf { it.size.toLong() }

    /** Drops the oldest titles (tail and head) until [extra] bytes more fit, never [keep] nor the playing one. */
    private fun makeRoom(extra: Long, keep: String, newTail: Boolean) {
        while ((newTail && tails.size >= MAX_TAILS) || keptBytes() + extra > MAX_KEPT_BYTES) {
            val oldest = tailOrder.firstOrNull { it != playingUrl && it != keep } ?: break
            tailOrder.remove(oldest)
            tails.remove(oldest)
            heads.remove(oldest)
        }
    }

    private fun keepTail(url: String, tail: TailBuffer) {
        tailOrder.remove(url)
        tails.remove(url)
        makeRoom(tail.size.toLong(), keep = url, newTail = true)
        tails[url] = tail
        tailOrder.add(url)
    }

    fun resolvedFor(url: String): String? {
        val entry = entries[url] ?: return null
        // A url whose tail is still in memory keeps its resolved link: dropping one would send the
        // player back through the redirect while the tail is served anyway. A dead link still falls
        // back to the original one in ForkPrewarmedDataSource.
        if (!tails.containsKey(url) && SystemClock.elapsedRealtime() - entry.atMs > TTL_MS) {
            entries.remove(url)
            return null
        }
        return entry.resolvedUrl
    }

    fun remember(url: String, resolvedUrl: String) {
        if (canonical(resolvedUrl) == canonical(url)) return
        entries.remove(url)
        entries.forkDropOldest(MAX_ENTRIES) { it.atMs }
        entries[url] = Entry(resolvedUrl, SystemClock.elapsedRealtime())
    }

    fun forget(url: String) {
        entries.remove(url)
        heads.remove(url)
        if (readyAt.remove(url) != null) publishReady()
    }

    /**
     * Follows the link's redirects with the player's own client; never throws. Returns the
     * AIOStreams placeholder name ("downloading", ...) when the link ends on one: the link is then
     * marked dead (see [ForkDeadLinks]) and nothing is kept for it.
     * [withTail] false = only resolve and check the link (backup sources): no tail in memory.
     * [maxTailBytes]: the tail grows up to this when the Matroska index is bigger than [TAIL_BYTES].
     */
    suspend fun prewarm(
        rawUrl: String,
        rawHeaders: Map<String, String>?,
        withTail: Boolean = true,
        maxTailBytes: Int = TAIL_BYTES,
        withHead: Boolean = true,
    ): String? {
        val request = PlayerMediaSourceFactory.normalizePlaybackRequest(rawUrl, rawHeaders)
        val url = request.url
        if (!isPrewarmable(url) || tails.containsKey(url)) return null
        if (!withTail && resolvedFor(url) != null) return null
        val startedAt = SystemClock.elapsedRealtime()
        // Set once the server answered the first request: a later failure is not "unreachable".
        var answered = false
        return try {
            runInterruptible(Dispatchers.IO) prewarm@{
                val client = PlayerPlaybackNetworking.createHttpClient(request.headers)
                // The head comes with the first request: one round trip less before the bolt (was a
                // separate 1 MB request after the tail, 0.3-0.7 s).
                val headFirst = withHead && withTail
                val firstBytes = if (headFirst) HEAD_KEEP_BYTES else HEAD_BYTES
                val call = Request.Builder().url(url).header("Range", "bytes=0-${firstBytes - 1}").apply {
                    if (request.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                        header("User-Agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
                    }
                }.build()
                var head: ByteArray? = null
                // The 1 MB head read with the first request, kept after the tail (heads live with their tail).
                var firstHead: HeadBuffer? = null
                // TorBox often answers 400 to the first hit and 206 a moment later: one retry.
                var first = client.newCall(call).execute()
                answered = true
                if (first.code >= 400) {
                    Log.i(TAG, "PREWARM code=${first.code} host=${first.request.url.host}, retrying in ${ERROR_RETRY_MS}ms")
                    first.close()
                    Thread.sleep(ERROR_RETRY_MS)
                    first = client.newCall(call).execute()
                }
                val (finalUrl, totalLength) = first.use { response ->
                    val finalUrl = response.request.url.toString()
                    val redirected = canonical(finalUrl) != canonical(url)
                    Log.i(
                        TAG,
                        "PREWARM code=${response.code} redirected=$redirected " +
                            "ms=${SystemClock.elapsedRealtime() - startedAt} host=${response.request.url.host}"
                    )
                    if (response.code >= 400) {
                        // Still an error after the retry (429 rate limit, expired link...): skip it before playback.
                        Log.w(TAG, "PLACEHOLDER HTTP_${response.code}: link marked dead")
                        ForkDeadLinks.markDead(rawUrl, url)
                        forget(url)
                        return@prewarm "HTTP_${response.code}"
                    }
                    val placeholder = ForkDeadLinks.placeholderName(finalUrl)
                    if (placeholder != null) {
                        Log.w(TAG, "PLACEHOLDER $placeholder: link marked dead")
                        ForkDeadLinks.markDead(rawUrl, url)
                        forget(url)
                        return@prewarm placeholder
                    }
                    val total = when (response.code) {
                        206 -> totalFromContentRange(response.header("Content-Range"))
                        200 -> response.header("Content-Length")?.trim()?.toLongOrNull()
                        else -> null
                    }
                    if (response.isSuccessful && ForkDeadLinks.isTooSmall(total)) {
                        // Some service's courtesy clip (e.g. ElfHosted slate.mp4), not the file.
                        Log.w(TAG, "PLACEHOLDER ${ForkDeadLinks.TOO_SMALL} bytes=$total host=${response.request.url.host}: link marked dead")
                        ForkDeadLinks.markDead(rawUrl, url)
                        forget(url)
                        return@prewarm ForkDeadLinks.TOO_SMALL
                    }
                    // Never read a 200 body: that would be the whole file.
                    if (response.code == 206) head = response.peekBody(HEAD_BYTES.toLong()).bytes()
                    val tracks = head?.let { ForkStreamIndex.mkvTracks(it) }
                    if (tracks != null) {
                        Log.i(
                            TAG,
                            "TRACKS audio=${tracks.audio.joinToString(",") { it.language.orEmpty() }} " +
                                "subs=${tracks.subtitles.joinToString(",") { it.language.orEmpty() }}"
                        )
                    }
                    if (tracks != null && ForkLanguageRules.surelyMissingItalian(tracks)) {
                        // Addon labels said Italian, the file says otherwise: skip it before playback.
                        Log.w(TAG, "PLACEHOLDER ${ForkDeadLinks.NO_ITALIAN}: link marked dead")
                        ForkDeadLinks.markDead(rawUrl, url)
                        forget(url)
                        return@prewarm ForkDeadLinks.NO_ITALIAN
                    }
                    if (response.isSuccessful && redirected) remember(url, finalUrl)
                    if (response.isSuccessful) markReady(url)
                    if (headFirst && response.code == 206 && total != null && total >= MIN_TAIL_FILE_BYTES &&
                        response.header("Content-Range")?.startsWith("bytes 0-") == true
                    ) {
                        firstHead = readFirstHead(response, total)
                    }
                    finalUrl to total.takeIf { response.code == 206 }
                }
                // The tail holds the Matroska index the player reads before the first frame.
                if (withTail && totalLength != null && totalLength >= MIN_TAIL_FILE_BYTES) {
                    val tailStartedAt = SystemClock.elapsedRealtime()
                    val headPeek = head
                    var indexAt = headPeek?.let { ForkStreamIndex.indexPosition(it) }
                    if (indexAt == null && headPeek != null && maxTailBytes > TAIL_BYTES) {
                        indexAt = mp4IndexPastPadding(client, call, finalUrl, headPeek, totalLength)
                    }
                    val tailBytes = tailSizeAt(indexAt, totalLength, maxTailBytes)
                    val start = totalLength - tailBytes
                    val tailCall = call.newBuilder()
                        .url(finalUrl)
                        .header("Range", "bytes=$start-${totalLength - 1}")
                        .build()
                    client.newCall(tailCall).execute().use { response ->
                        val range = response.header("Content-Range")
                        val bytes = if (response.code == 206 &&
                            range?.startsWith("bytes $start-") == true &&
                            totalFromContentRange(range) == totalLength
                        ) response.body?.bytes() else null
                        if (bytes != null && bytes.size == tailBytes) {
                            keepTail(url, TailBuffer(totalLength, bytes))
                            if (preparedLinks.size >= MAX_ENTRIES) {
                                // Links whose tail went to other titles go first; the kept tails are far fewer.
                                preparedLinks.entries.removeIf { !tails.containsKey(it.value) }
                            }
                            preparedLinks[rawUrl] = url
                        }
                        Log.i(
                            TAG,
                            "TAIL code=${response.code} kept=${bytes?.size == tailBytes} bytes=$tailBytes " +
                                "ms=${SystemClock.elapsedRealtime() - tailStartedAt}"
                        )
                    }
                }
                // The head holds the file header: the player reads it from memory, not from a new connection.
                val readHead = firstHead
                if (readHead != null && totalLength != null) {
                    keepHead(url, readHead)
                    // Last on purpose: Play pressed meanwhile finds the index and the 1 MB head already kept.
                    growHead(client, call, finalUrl, readHead)?.let { keepHead(url, it) }
                } else if (withHead && withTail && totalLength != null && totalLength >= MIN_TAIL_FILE_BYTES) {
                    // The first answer was shorter than asked: the head on its own request, as before.
                    val headStartedAt = SystemClock.elapsedRealtime()
                    val headBytes = HEAD_KEEP_BYTES
                    val headCall = call.newBuilder()
                        .url(finalUrl)
                        .header("Range", "bytes=0-${headBytes - 1}")
                        .build()
                    client.newCall(headCall).execute().use { response ->
                        val range = response.header("Content-Range")
                        val bytes = if (response.code == 206 &&
                            range?.startsWith("bytes 0-") == true &&
                            totalFromContentRange(range) == totalLength
                        ) response.body?.bytes() else null
                        if (bytes != null && bytes.size == headBytes) {
                            keepHead(url, HeadBuffer(totalLength, bytes))
                        }
                        Log.i(
                            TAG,
                            "HEAD code=${response.code} kept=${bytes?.size == headBytes} bytes=$headBytes " +
                                "ms=${SystemClock.elapsedRealtime() - headStartedAt}"
                        )
                    }
                }
                null
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "PREWARM failed after ${SystemClock.elapsedRealtime() - startedAt}ms: ${e.javaClass.simpleName}")
            if (!answered && isUnreachable(e)) {
                // Nothing answers at that address (an addon server switched off...): the link cannot
                // play, so it is not shown as ready and autoplay picks another source.
                Log.w(TAG, "PLACEHOLDER ${ForkDeadLinks.UNREACHABLE}: link marked dead")
                ForkDeadLinks.markDead(rawUrl, url)
                forget(url)
                ForkDeadLinks.UNREACHABLE
            } else null
        }
    }

    /**
     * The rest of the first answer up to [HEAD_KEEP_BYTES] (its first 64 KB were only peeked), or null when the
     * server sent less. A read error keeps the prewarm going: the tail comes on a new connection.
     */
    private fun readFirstHead(response: okhttp3.Response, totalLength: Long): HeadBuffer? {
        val startedAt = SystemClock.elapsedRealtime()
        val bytes = try {
            response.body?.bytes()
        } catch (e: java.io.IOException) {
            // A plain InterruptedIOException is the prewarm being cancelled: stop there.
            if (e is java.io.InterruptedIOException && e !is java.net.SocketTimeoutException) throw e
            Log.w(TAG, "HEAD with first request failed: ${e.javaClass.simpleName}")
            null
        }
        val kept = bytes?.takeIf { it.size == HEAD_KEEP_BYTES }
        Log.i(
            TAG,
            "HEAD code=206 kept=${kept != null} bytes=$HEAD_KEEP_BYTES " +
                "ms=${SystemClock.elapsedRealtime() - startedAt} first=true"
        )
        return kept?.let { HeadBuffer(totalLength, it) }
    }

    /**
     * [head] grown up to the first Cluster when the file header is bigger than it (see [grownHeadSize]), or null
     * when it is not or the server answers something else: the 1 MB head stays.
     */
    private fun growHead(client: okhttp3.OkHttpClient, call: Request, finalUrl: String, head: HeadBuffer): HeadBuffer? {
        val size = grownHeadSize(head.bytes, head.totalLength) ?: return null
        val startedAt = SystemClock.elapsedRealtime()
        val from = head.size
        val restCall = call.newBuilder().url(finalUrl).header("Range", "bytes=$from-${size - 1}").build()
        return client.newCall(restCall).execute().use { response ->
            val range = response.header("Content-Range")
            val grown = if (response.code == 206 &&
                range?.startsWith("bytes $from-${size - 1}/") == true &&
                totalFromContentRange(range) == head.totalLength
            ) response.body?.byteStream()?.let { rest ->
                val bytes = head.bytes.copyOf(size)
                java.io.DataInputStream(rest).readFully(bytes, from, size - from)
                HeadBuffer(head.totalLength, bytes)
            } else null
            Log.i(
                TAG,
                "HEAD grown code=${response.code} kept=${grown != null} bytes=$size " +
                    "ms=${SystemClock.elapsedRealtime() - startedAt}"
            )
            grown
        }
    }

    /** Size of the head that reaches the first Cluster, or null when [head] is enough or it would pass [MAX_HEAD_BYTES]. */
    internal fun grownHeadSize(head: ByteArray, totalLength: Long): Int? {
        val next = ForkStreamIndex.mkvElementPastHead(head) ?: return null
        // Close to the limit the margin shrinks, it is not worth losing the whole head for it.
        val size = minOf(next + HEAD_MARGIN_BYTES, MAX_HEAD_BYTES.toLong())
        return if (next < size && size < totalLength) size.toInt() else null
    }

    /**
     * Exactly the index (Matroska Cues, MP4 moov) to the end of the file when the header tells where it starts
     * and it fits in [maxTailBytes], however small: the player opens the file right there (seen 40 KB to 3 MB on
     * 70 Matroska files, only Tags after the Cues). Unknown or bigger index: the fixed [TAIL_BYTES], as before.
     */
    internal fun tailSize(head: ByteArray?, totalLength: Long, maxTailBytes: Int): Int =
        tailSizeAt(head?.let { ForkStreamIndex.indexPosition(it) }, totalLength, maxTailBytes)

    /** Same, from the index position ([indexAt] null = unknown). */
    internal fun tailSizeAt(indexAt: Long?, totalLength: Long, maxTailBytes: Int): Int {
        val cues = indexAt ?: return TAIL_BYTES
        val needed = totalLength - cues
        return if (needed in 1..maxTailBytes.toLong()) needed.toInt() else TAIL_BYTES
    }

    /**
     * MP4 with a padding box past [head] (free/skip/wide): reads the next box headers (16 bytes
     * each, at most [MP4_BOX_HOPS]) until the media data; the moov starts where the mdat ends.
     */
    private fun mp4IndexPastPadding(
        client: okhttp3.OkHttpClient,
        call: Request,
        finalUrl: String,
        head: ByteArray,
        totalLength: Long,
    ): Long? {
        var pos = ForkStreamIndex.mp4BoxPastHead(head) ?: return null
        repeat(MP4_BOX_HOPS) {
            if (pos + 16 > totalLength) return null
            val boxCall = call.newBuilder().url(finalUrl).header("Range", "bytes=$pos-${pos + 15}").build()
            val box = client.newCall(boxCall).execute().use { response ->
                if (response.code != 206) null else response.body?.bytes()?.let { ForkStreamIndex.mp4Box(it) }
            }
            Log.i(TAG, "MP4 box at $pos: ${box?.first} size=${box?.second}")
            when {
                box == null -> return null
                box.first == "mdat" -> return (pos + box.second).takeIf { it < totalLength }
                ForkStreamIndex.isMp4Padding(box.first) -> pos += box.second
                else -> return null
            }
        }
        return null
    }

    /** Connection refused, no route or unknown host: the server is not there (a timeout is not counted). */
    internal fun isUnreachable(e: Throwable): Boolean =
        e is java.net.ConnectException || e is java.net.NoRouteToHostException || e is java.net.UnknownHostException

    private fun isPrewarmable(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (PlayerMediaSourceFactory.isLoopbackUrl(url)) return false
        val path = parsed.encodedPath.lowercase()
        return !path.endsWith(".m3u8") && !path.endsWith(".mpd")
    }

    internal fun totalFromContentRange(header: String?): Long? =
        header?.substringAfterLast('/', "")?.trim()?.toLongOrNull()?.takeIf { it > 0 }

    private fun canonical(url: String): String = url.toHttpUrlOrNull()?.toString() ?: url
}

/**
 * Fork: a full map of remembered links drops its oldest entries (by [at]) until one more fits, instead of
 * starting over: the titles prepared last keep their links.
 */
internal fun <V> MutableMap<String, V>.forkDropOldest(max: Int, at: (V) -> Long) {
    while (size >= max) {
        val oldest = this.entries.minByOrNull { at(it.value) }?.key ?: return
        remove(oldest)
    }
}

/** Bytes of a stream kept in memory, at file positions [start, end). Pure Kotlin so it can be unit tested. */
internal open class KeptBytes(val start: Long, private val bytes: ByteArray) {
    val end: Long get() = start + bytes.size
    val size: Int get() = bytes.size

    /** Copies up to [length] bytes at [position]; -1 outside the kept range. */
    fun copy(position: Long, target: ByteArray, offset: Int, length: Int): Int {
        val n = count(position, length)
        if (n <= 0) return -1
        System.arraycopy(bytes, (position - start).toInt(), target, offset, n)
        return n
    }

    fun copy(position: Long, target: java.nio.ByteBuffer, length: Int): Int {
        val n = count(position, minOf(length, target.remaining()))
        if (n <= 0) return -1
        target.put(bytes, (position - start).toInt(), n)
        return n
    }

    private fun count(position: Long, length: Int): Int =
        if (position < start || position >= end) 0 else minOf(length.toLong(), end - position).toInt()
}

/** The last bytes of a stream, kept in memory. */
internal class TailBuffer(val totalLength: Long, bytes: ByteArray) : KeptBytes(totalLength - bytes.size, bytes) {
    /** True when a read of [length] bytes (-1 = to the end) at [position] lies entirely in the tail. */
    fun covers(position: Long, length: Long): Boolean {
        if (position < start || position >= totalLength) return false
        return length < 0 || position + length <= totalLength
    }
}

/**
 * The first bytes of a stream (the file header, [ForkLinkPrewarm.HEAD_KEEP_BYTES] or more), kept in memory: the
 * player reads them without a connection and goes on from the network where they end (see ForkPrewarmedDataSource).
 */
internal class HeadBuffer(val totalLength: Long, val bytes: ByteArray) : KeptBytes(0, bytes)

/**
 * The link led to a placeholder video (AIOStreams clip or a file too small to be the content). A FileNotFoundException, so the default
 * load error policy fails the source at once instead of retrying the same placeholder.
 */
internal class ForkPlaceholderException(message: String) : java.io.FileNotFoundException(message)

/**
 * Opens [originalUrl] at its resolved location when one is known (prewarmed by the detail page or
 * learned from an earlier open), so neither the first open nor the seeks repeat the redirect.
 * Any failure on the resolved url drops it and retries the original link once.
 */
@OptIn(UnstableApi::class)
internal class ForkPrewarmedDataSource(
    private val upstream: DataSource,
    private val originalUrl: String
) : DataSource by upstream, androidx.media3.common.ByteBufferDataReader {

    // Set while an open is served from memory (prefetched tail or head) instead of the network.
    private var tail: KeptBytes? = null
    private var tailPosition = 0L
    private var tailRemaining = 0L
    private var tailUri: Uri? = null
    // Head opens only: what is left to read from the network once the memory runs out
    // (C.LENGTH_UNSET = to the end of the file, 0 = nothing) and the open it continues.
    private var netRemaining = 0L
    private var memSpec: DataSpec? = null

    // Diagnostics (tag ForkDS): one line per open and per close, with read counts and timings.
    private val dsId = nextDsId.incrementAndGet()
    private var openedAtMs = 0L
    private var firstReadAtMs = 0L
    private var arrayReads = 0
    private var bufferReads = 0
    private var bytesRead = 0L
    private var lastCloseAtMs = 0L

    private fun countRead(n: Int, byteBuffer: Boolean) {
        if (firstReadAtMs == 0L) firstReadAtMs = SystemClock.elapsedRealtime()
        if (byteBuffer) bufferReads++ else arrayReads++
        if (n > 0) bytesRead += n
    }

    private fun logOpen(kind: String, dataSpec: DataSpec, length: Long, startedAt: Long) {
        val now = SystemClock.elapsedRealtime()
        val gap = if (lastCloseAtMs > 0) now - lastCloseAtMs else -1
        Log.i(
            DIAG_TAG,
            "OPEN#$dsId $kind pos=${dataSpec.position} reqLen=${dataSpec.length} len=$length " +
                "openMs=${now - startedAt} gapSinceCloseMs=$gap bb=${supportsByteBufferRead()} " +
                "thread=${Thread.currentThread().name}"
        )
        openedAtMs = now
        firstReadAtMs = 0L
        arrayReads = 0
        bufferReads = 0
        bytesRead = 0L
    }

    private fun logClose(kind: String) {
        val now = SystemClock.elapsedRealtime()
        val firstRead = if (firstReadAtMs > 0) firstReadAtMs - openedAtMs else -1
        Log.i(
            DIAG_TAG,
            "CLOSE#$dsId $kind openForMs=${if (openedAtMs > 0) now - openedAtMs else -1} " +
                "firstReadMs=$firstRead arrayReads=$arrayReads bufferReads=$bufferReads bytes=$bytesRead"
        )
        lastCloseAtMs = now
        openedAtMs = 0L
    }

    override fun supportsByteBufferRead(): Boolean =
        upstream is androidx.media3.common.ByteBufferDataReader && upstream.supportsByteBufferRead()

    override fun read(buffer: java.nio.ByteBuffer, length: Int): Int {
        if (tail != null && tailRemaining <= 0 && netRemaining != 0L) continueFromNetwork()
        val t = tail ?: return (upstream as androidx.media3.common.ByteBufferDataReader).read(buffer, length)
            .also { countRead(it, byteBuffer = true) }
        if (tailRemaining <= 0) return C.RESULT_END_OF_INPUT.also { countRead(it, byteBuffer = true) }
        val n = t.copy(tailPosition, buffer, minOf(length.toLong(), tailRemaining).toInt())
        countRead(n, byteBuffer = true)
        if (n < 0) return C.RESULT_END_OF_INPUT
        tailPosition += n
        tailRemaining -= n
        return n
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (tail != null && tailRemaining <= 0 && netRemaining != 0L) continueFromNetwork()
        val t = tail ?: return upstream.read(buffer, offset, length).also { countRead(it, byteBuffer = false) }
        if (tailRemaining <= 0) return C.RESULT_END_OF_INPUT.also { countRead(it, byteBuffer = false) }
        val n = t.copy(tailPosition, buffer, offset, minOf(length.toLong(), tailRemaining).toInt())
        countRead(n, byteBuffer = false)
        if (n < 0) return C.RESULT_END_OF_INPUT
        tailPosition += n
        tailRemaining -= n
        return n
    }

    override fun getUri(): Uri? = tailUri ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (tail != null) emptyMap() else upstream.responseHeaders

    override fun close() {
        if (tail != null) {
            logClose("tail")
            tail = null
            tailUri = null
            netRemaining = 0L
            memSpec = null
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        upstream.close()
        if (openedAtMs > 0) logClose("net closeMs=${SystemClock.elapsedRealtime() - startedAt}")
    }

    override fun open(dataSpec: DataSpec): Long {
        val startedAt = SystemClock.elapsedRealtime()
        if (dataSpec.uri.toString() != originalUrl) {
            return upstream.open(dataSpec).also { logOpen("other", dataSpec, it, startedAt) }
        }
        ForkLinkPrewarm.markPlaying(originalUrl)
        ForkLinkPrewarm.tailFor(originalUrl)
            ?.takeIf { it.covers(dataSpec.position, dataSpec.length) }
            ?.let { t ->
                val available = t.totalLength - dataSpec.position
                tail = t
                tailPosition = dataSpec.position
                tailRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
                tailUri = Uri.parse(ForkLinkPrewarm.resolvedFor(originalUrl) ?: originalUrl)
                Log.i("ForkPrewarm", "TAIL_HIT pos=${dataSpec.position} len=$tailRemaining")
                logOpen("tail", dataSpec, tailRemaining, startedAt)
                return tailRemaining
            }
        ForkLinkPrewarm.headFor(originalUrl)
            ?.takeIf { dataSpec.position >= 0 && dataSpec.position < it.end }
            ?.let { h ->
                val wanted = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                    h.totalLength - dataSpec.position
                } else dataSpec.length
                val fromMemory = minOf(wanted, h.end - dataSpec.position)
                tail = h
                tailPosition = dataSpec.position
                tailRemaining = fromMemory
                netRemaining = wanted - fromMemory
                memSpec = dataSpec
                tailUri = Uri.parse(ForkLinkPrewarm.resolvedFor(originalUrl) ?: originalUrl)
                Log.i("ForkPrewarm", "HEAD_HIT pos=${dataSpec.position} mem=$fromMemory net=$netRemaining")
                logOpen("head", dataSpec, wanted, startedAt)
                return wanted
            }
        ForkLinkPrewarm.resolvedFor(originalUrl)?.let { resolved ->
            try {
                return upstream.open(dataSpec.withUri(Uri.parse(resolved)))
                    .also { logOpen("resolved", dataSpec, it, startedAt) }
            } catch (e: IOException) {
                // The loader was cancelled (seek, track change, release): not the link's fault.
                if (isCancellation(e)) throw e
                Log.w("ForkPrewarm", "resolved url failed (${e.javaClass.simpleName}), back to the original link")
                ForkLinkPrewarm.forget(originalUrl)
                runCatching { upstream.close() }
            }
        }
        val length = upstream.open(dataSpec)
        val landedOn = upstream.uri?.toString()
        ForkDeadLinks.placeholderName(landedOn)?.let { name ->
            // AIOStreams answered with its placeholder video: fail the source so the upstream
            // "fallback to next source" can take over, and keep autoplay away from it.
            Log.w("ForkPrewarm", "PLACEHOLDER $name while opening: link marked dead")
            ForkDeadLinks.markDead(originalUrl)
            ForkLinkPrewarm.forget(originalUrl)
            runCatching { upstream.close() }
            throw ForkPlaceholderException(ForkDeadLinks.describe(name))
        }
        if (ForkDeadLinks.isTooSmall(wholeFileLength(dataSpec, length))) {
            // A courtesy clip from whatever service (ElfHosted slate.mp4...), not the file: same as above.
            Log.w("ForkPrewarm", "PLACEHOLDER ${ForkDeadLinks.TOO_SMALL} len=$length while opening: link marked dead")
            ForkDeadLinks.markDead(originalUrl)
            ForkLinkPrewarm.forget(originalUrl)
            runCatching { upstream.close() }
            throw ForkPlaceholderException(ForkDeadLinks.describe(ForkDeadLinks.TOO_SMALL))
        }
        landedOn?.let { ForkLinkPrewarm.remember(originalUrl, it) }
        ForkLinkPrewarm.markReady(originalUrl)
        logOpen("original", dataSpec, length, startedAt)
        return length
    }

    /**
     * The head ran out inside an open: goes on from the network at the same position, on the
     * resolved url (else the original link). The head stays: the next open (index, then the first
     * frames) reads it again.
     */
    private fun continueFromNetwork() {
        val spec = memSpec ?: return
        val startedAt = SystemClock.elapsedRealtime()
        val remaining = netRemaining
        val next = spec.subrange(tailPosition - spec.position, remaining)
        logClose("head")
        tail = null
        tailUri = null
        netRemaining = 0L
        memSpec = null
        val resolved = ForkLinkPrewarm.resolvedFor(originalUrl)
        if (resolved != null) {
            try {
                checkSameFile(upstream.open(next.withUri(Uri.parse(resolved))), remaining)
                logOpen("head->net", next, remaining, startedAt)
                return
            } catch (e: IOException) {
                if (isCancellation(e)) throw e
                Log.w("ForkPrewarm", "resolved url failed after the head (${e.javaClass.simpleName}), back to the original link")
                ForkLinkPrewarm.forget(originalUrl)
                runCatching { upstream.close() }
            }
        }
        checkSameFile(upstream.open(next), remaining)
        logOpen("head->original", next, remaining, startedAt)
    }

    /** The network must go on with the same file the head came from, else nothing is mixed. */
    private fun checkSameFile(opened: Long, expected: Long) {
        if (opened == C.LENGTH_UNSET.toLong() || opened == expected) return
        Log.w("ForkPrewarm", "file changed after the head ($opened != $expected bytes left)")
        ForkLinkPrewarm.forget(originalUrl)
        runCatching { upstream.close() }
        throw IOException("file changed after the prefetched head")
    }

    /**
     * Size of the whole file behind an open, or null when unknown: the Content-Range total, else the
     * opened length when the open asked for the whole file from the start (never a chunk's length).
     */
    private fun wholeFileLength(dataSpec: DataSpec, length: Long): Long? {
        val range = upstream.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()
        ForkLinkPrewarm.totalFromContentRange(range)?.let { return it }
        val wholeFileAsked = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
        return length.takeIf { wholeFileAsked && it != C.LENGTH_UNSET.toLong() }
    }

    companion object {
        private const val DIAG_TAG = "ForkDS"

        internal fun isCancellation(e: Throwable): Boolean {
            var cause: Throwable? = e
            while (cause != null) {
                if (cause is java.io.InterruptedIOException && cause !is java.net.SocketTimeoutException) return true
                if (cause is InterruptedException) return true
                cause = cause.cause
            }
            return Thread.currentThread().isInterrupted
        }
        private val nextDsId = java.util.concurrent.atomic.AtomicInteger()
    }

    class Factory(
        private val upstream: DataSource.Factory,
        private val originalUrl: String
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ForkPrewarmedDataSource(upstream.createDataSource(), originalUrl)
    }
}
