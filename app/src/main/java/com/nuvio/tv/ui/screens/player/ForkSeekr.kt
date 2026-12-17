package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fork: seek-bar thumbnails from Seekr (api.seekr.tv). One /sprites request per title and
 * duration gives a signed WebVTT; every cue (10 s) points at a 320x180 tile of a 3200x1800
 * JPEG sheet. Sheets are downloaded when the seek reaches them, at most two kept decoded.
 * No key, title not covered, network error: no thumbnail, the seek overlay stays upstream.
 */
internal object ForkSeekr {
    private const val TAG = "ForkSeekr"
    private const val RETRY_MISSING_MS = 30 * 60 * 1000L

    /** Who is playing, without the duration (that comes from the player). */
    data class Title(val query: String)

    data class Cue(
        val startMs: Long,
        val endMs: Long,
        val sheetUrl: String,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int
    ) {
        val key: String get() = "$sheetUrl#$x,$y"
    }

    class Track(private val cues: List<Cue>) {
        fun cueAt(positionMs: Long): Cue? {
            if (cues.isEmpty()) return null
            var lo = 0
            var hi = cues.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cue = cues[mid]
                when {
                    positionMs < cue.startMs -> hi = mid - 1
                    positionMs >= cue.endMs -> lo = mid + 1
                    else -> return cue
                }
            }
            // Past the last cue (file a bit longer than Seekr's source): keep the last tile.
            return if (positionMs >= cues.last().endMs) cues.last() else null
        }
    }

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    // Downloads run here, not in the overlay's composition: the overlay hides after a few
    // seconds and must not throw away a sheet that was almost downloaded.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tracks = ConcurrentHashMap<String, Track>()
    private val missing = ConcurrentHashMap<String, Long>()
    private val trackJobs = ConcurrentHashMap<String, Deferred<Track?>>()
    private val sheetJobs = ConcurrentHashMap<String, Deferred<Bitmap?>>()
    private val sheets = LruCache<String, Bitmap>(2)
    private val tiles = LruCache<String, ImageBitmap>(60)

    val enabled: Boolean get() = BuildConfig.SEEKR_API_KEY.isNotBlank()

    /**
     * Movies: imdb_id / tmdb_id. Series: show_imdb_id / show_tmdb_id + season + episode.
     * Anything else (kitsu, live, unknown ids) gets no thumbnails.
     */
    fun titleFor(contentId: String?, contentType: String?, season: Int?, episode: Int?): Title? {
        if (!enabled) return null
        val id = contentId?.trim().orEmpty()
        val imdb = Regex("^(tt\\d+)").find(id)?.groupValues?.get(1)
        val tmdb = Regex("^tmdb:(\\d+)").find(id)?.groupValues?.get(1)
        val isSeries = contentType == "series" || contentType == "tv"
        return when {
            isSeries && season != null && episode != null && imdb != null ->
                Title("show_imdb_id=$imdb&season=$season&episode=$episode")
            isSeries && season != null && episode != null && tmdb != null ->
                Title("show_tmdb_id=$tmdb&season=$season&episode=$episode")
            !isSeries && imdb != null -> Title("imdb_id=$imdb")
            !isSeries && tmdb != null -> Title("tmdb_id=$tmdb")
            else -> null
        }
    }

    fun cachedTrack(title: Title, durationMs: Long): Track? = tracks[trackKey(title, durationMs)]

    private fun trackKey(title: Title, durationMs: Long) = "${title.query}&duration_ms=${durationMs / 1000 * 1000}"

    suspend fun track(title: Title, durationMs: Long): Track? {
        if (durationMs <= 0) return null
        val key = trackKey(title, durationMs)
        tracks[key]?.let { return it }
        val missedAt = missing[key]
        if (missedAt != null && System.currentTimeMillis() - missedAt < RETRY_MISSING_MS) return null
        val job = trackJobs.getOrPut(key) {
            scope.async {
                val loaded = runCatching { fetchTrack(key) }
                    .onFailure { Log.w(TAG, "TRACK error ${title.query}: ${it.message}") }
                    .getOrNull()
                if (loaded == null) missing[key] = System.currentTimeMillis() else tracks[key] = loaded
                trackJobs.remove(key)
                loaded
            }
        }
        return job.await()
    }

    private fun fetchTrack(key: String): Track? {
        val request = Request.Builder()
            .url("https://api.seekr.tv/sprites?$key")
            .header("X-API-Key", BuildConfig.SEEKR_API_KEY)
            .build()
        val body = client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                Log.i(TAG, "TRACK none http=${response.code} ${text.take(120)}")
                return null
            }
            text
        }
        val json = JSONObject(body)
        val vttUrl = json.optString("vtt_url").takeIf { it.isNotBlank() } ?: return null
        val vtt = client.newCall(Request.Builder().url(vttUrl).build()).execute().use { response ->
            if (!response.isSuccessful) {
                Log.i(TAG, "VTT http=${response.code}")
                return null
            }
            response.body?.string().orEmpty()
        }
        val cues = parseVtt(vtt, vttUrl)
        Log.i(
            TAG,
            "TRACK ok title=${json.optString("title")} exact=${json.optBoolean("exact")} " +
                "source=${json.optLong("source_duration_ms")} cues=${cues.size}"
        )
        return cues.takeIf { it.isNotEmpty() }?.let { Track(it) }
    }

    internal fun parseVtt(text: String, baseUrl: String): List<Cue> {
        val cues = ArrayList<Cue>()
        val lines = text.lineSequence().map { it.trim() }.toList()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val arrow = line.indexOf("-->")
            if (arrow > 0 && i + 1 < lines.size) {
                val start = parseTime(line.substring(0, arrow).trim())
                val end = parseTime(line.substring(arrow + 3).trim().substringBefore(' '))
                val target = lines[i + 1]
                val hash = target.lastIndexOf("#xywh=")
                if (start != null && end != null && hash > 0) {
                    val parts = target.substring(hash + 6).split(',').mapNotNull { it.trim().toIntOrNull() }
                    if (parts.size == 4) {
                        val url = runCatching { baseUrl.toHttpUrl().resolve(target.substring(0, hash)).toString() }
                            .getOrNull() ?: target.substring(0, hash)
                        cues += Cue(start, end, url, parts[0], parts[1], parts[2], parts[3])
                    }
                }
                i += 2
            } else {
                i++
            }
        }
        cues.sortBy { it.startMs }
        return cues
    }

    private fun parseTime(value: String): Long? {
        val parts = value.split(':')
        if (parts.size !in 2..3) return null
        val secParts = parts.last().split('.')
        val seconds = secParts[0].toLongOrNull() ?: return null
        val millis = secParts.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0L
        val minutes = parts[parts.size - 2].toLongOrNull() ?: return null
        val hours = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + millis
    }

    fun cachedTile(cue: Cue): ImageBitmap? = tiles.get(cue.key)

    suspend fun tile(cue: Cue): ImageBitmap? {
        tiles.get(cue.key)?.let { return it }
        val sheet = sheets.get(cue.sheetUrl) ?: sheetJobs.getOrPut(cue.sheetUrl) {
            scope.async {
                val bitmap = runCatching { downloadSheet(cue.sheetUrl) }
                    .onFailure { Log.w(TAG, "SHEET error: ${it.message}") }
                    .getOrNull()
                if (bitmap != null) sheets.put(cue.sheetUrl, bitmap)
                sheetJobs.remove(cue.sheetUrl)
                bitmap
            }
        }.await() ?: return null
        val x = cue.x.coerceIn(0, sheet.width - 1)
        val y = cue.y.coerceIn(0, sheet.height - 1)
        val w = cue.w.coerceAtMost(sheet.width - x)
        val h = cue.h.coerceAtMost(sheet.height - y)
        if (w <= 0 || h <= 0) return null
        return Bitmap.createBitmap(sheet, x, y, w, h).asImageBitmap().also { tiles.put(cue.key, it) }
    }

    private fun downloadSheet(url: String): Bitmap? {
        val started = System.currentTimeMillis()
        val bytes = client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) {
                Log.i(TAG, "SHEET http=${response.code}")
                return null
            }
            response.body?.bytes()
        } ?: return null
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        Log.i(TAG, "SHEET ${bitmap?.width}x${bitmap?.height} bytes=${bytes.size} ms=${System.currentTimeMillis() - started}")
        return bitmap
    }
}

/**
 * The thumbnail for [positionMs], or null while there is none (no title, loading, error).
 * While the next tile loads the previous one stays, so scrubbing does not flicker.
 */
@Composable
internal fun rememberForkSeekrThumb(title: ForkSeekr.Title?, positionMs: Long, durationMs: Long): ImageBitmap? {
    if (title == null || durationMs <= 0) return null
    var track by remember(title, durationMs / 1000) { mutableStateOf(ForkSeekr.cachedTrack(title, durationMs)) }
    LaunchedEffect(title, durationMs / 1000) {
        if (track == null) track = ForkSeekr.track(title, durationMs)
    }
    val cue = track?.cueAt(positionMs)
    var shown by remember(title, durationMs / 1000) { mutableStateOf<ImageBitmap?>(null) }
    val cached = cue?.let { ForkSeekr.cachedTile(it) }
    if (cached != null && cached !== shown) shown = cached
    LaunchedEffect(cue?.key) {
        if (cue != null && cached == null) {
            ForkSeekr.tile(cue)?.let { shown = it }
        }
    }
    return shown
}

private val SeekrThumbWidth = 256.dp
private val SeekrThumbHeight = 144.dp

/** Netflix-style single thumbnail centred on the seek point, clamped to the bar, time under it. */
@Composable
internal fun ForkSeekrThumbRow(thumb: ImageBitmap, positionMs: Long, durationMs: Long) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val fraction = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
        val maxStart = (maxWidth - SeekrThumbWidth).coerceAtLeast(0.dp)
        val start = (maxWidth * fraction - SeekrThumbWidth / 2).coerceIn(0.dp, maxStart)
        Column(
            modifier = Modifier
                .offset(x = start)
                .width(SeekrThumbWidth),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val shape = RoundedCornerShape(12.dp)
            Box(
                modifier = Modifier
                    .size(SeekrThumbWidth, SeekrThumbHeight)
                    .shadow(12.dp, shape)
                    .clip(shape)
            ) {
                Image(
                    bitmap = thumb,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(SeekrThumbWidth, SeekrThumbHeight)
                )
                Box(
                    modifier = Modifier
                        .size(SeekrThumbWidth, SeekrThumbHeight)
                        .border(2.dp, Color.White, shape)
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = formatTime(positionMs),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.95f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
