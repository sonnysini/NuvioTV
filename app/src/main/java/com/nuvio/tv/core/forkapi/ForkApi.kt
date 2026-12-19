package com.nuvio.tv.core.forkapi

// Fork feature (sonnysini): diagnostics + settings API on the LAN.
// Self-contained: upstream files only register what is on screen (one line each).
//
//   GET /state    screen, app version, player and stream-screen summaries
//   GET /player   what the player is really playing (video/audio format, tracks, position)
//   GET /streams  the stream screen's sources, statuses, priority levels and autoplay pick
//   GET /log      the app's own Fork* log lines (?lines=300&grep=ForkStream)
//   GET|POST /settings, /prefs   every app setting, read and write (see ForkSettings.kt)
//
// Every request needs the token shown in Settings (header X-Token or ?token=).

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import com.google.gson.GsonBuilder
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.player.AutoPlayPriority
import com.nuvio.tv.core.player.PlayerSessionTracker
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.screens.player.PlayerRuntimeController
import com.nuvio.tv.ui.screens.player.TrackInfo
import com.nuvio.tv.ui.screens.player.hevcSpsColorTransfer
import com.nuvio.tv.ui.screens.stream.StreamScreenViewModel
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object ForkApi {
    private const val TAG = "ForkApi"
    const val PORT = 8790
    private const val PREFS = "fork_api"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TOKEN = "token"

    private var prefs: SharedPreferences? = null
    @Volatile private var settings: ForkSettings? = null
    private var server: Server? = null
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile private var playerRef: WeakReference<PlayerRuntimeController>? = null
    @Volatile private var streamsRef: WeakReference<StreamScreenViewModel>? = null
    @Volatile private var playerOpen = false
    @Volatile private var route: String? = null
    @Volatile private var routeArgs: Map<String, String> = emptyMap()

    private val gson = GsonBuilder().serializeNulls().setPrettyPrinting().create()
    private val main = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        settings = ForkSettings(context.applicationContext)
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            PlayerSessionTracker.isSessionOpen.collect { playerOpen = it }
        }
        // adb-only switch (apps cannot set debug.* properties): `setprop debug.nuviosonny.api 1|0`,
        // read at process start, so the API can be turned on without the TV screen.
        when (sysProp("debug.nuviosonny.api")) {
            "1" -> { p.edit().putBoolean(KEY_ENABLED, true).apply(); start() }
            "0" -> { p.edit().putBoolean(KEY_ENABLED, false).apply() }
            else -> if (p.getBoolean(KEY_ENABLED, false)) start()
        }
    }

    private fun sysProp(key: String): String? = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, key) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }

    // ---- registration hooks (one line each in upstream files) ----

    fun attachPlayer(controller: PlayerRuntimeController) { playerRef = WeakReference(controller) }
    fun attachStreams(viewModel: StreamScreenViewModel) { streamsRef = WeakReference(viewModel) }
    // Only harmless navigation arguments: stream URLs carry debrid API keys.
    private val SAFE_ARGS = setOf(
        "contentId", "contentType", "contentName", "title", "videoId", "season", "episode",
        "episodeTitle", "year", "addonName", "streamName", "filename", "profileId",
        "autoPlayNav", "fromLinkCache", "itemId", "type", "id"
    )

    fun onRoute(newRoute: String?, args: Bundle?) {
        route = newRoute?.substringBefore('?')?.substringBefore('/')
        routeArgs = args?.keySet()?.filter { it in SAFE_ARGS }?.associateWith { key ->
            @Suppress("DEPRECATION")
            args.get(key)?.toString().orEmpty()
        }?.filterValues { it.isNotEmpty() }.orEmpty()
    }

    // ---- settings ----

    fun token(): String {
        val p = prefs ?: return ""
        p.getString(KEY_TOKEN, null)?.let { return it }
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val rnd = SecureRandom()
        val fresh = (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
        p.edit().putString(KEY_TOKEN, fresh).apply()
        return fresh
    }

    fun setEnabled(on: Boolean) {
        prefs?.edit()?.putBoolean(KEY_ENABLED, on)?.apply()
        if (on) start() else stop()
    }

    fun lanAddress(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun start() {
        if (server != null) { _enabled.value = true; return }
        token()
        val s = Server()
        runCatching { s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }
            .onSuccess {
                server = s
                _enabled.value = true
                Log.i(TAG, "listening on ${lanAddress()}:$PORT token=${token()}")
            }
            .onFailure {
                Log.w(TAG, "start failed: ${it.message}")
                _enabled.value = false
            }
    }

    private fun stop() {
        server?.stop()
        server = null
        _enabled.value = false
    }

    // ---- snapshots ----

    private fun state(): Map<String, Any?> = linkedMapOf(
        "app" to mapOf(
            "package" to BuildConfig.APPLICATION_ID,
            "version" to BuildConfig.VERSION_NAME,
            "versionCode" to BuildConfig.VERSION_CODE
        ),
        "screen" to route,
        "screenArgs" to routeArgs,
        "player" to playerSummary(),
        "streams" to streamsSummary(),
        "debug" to mapOf(
            "playerAttached" to (playerRef?.get() != null),
            "playerSessionOpen" to playerOpen,
            "streamsAttached" to (streamsRef?.get() != null)
        )
    )

    private fun activePlayer(): PlayerRuntimeController? =
        if (playerOpen || route == "player") playerRef?.get() else null

    private fun playerSummary(): Map<String, Any?>? {
        val c = activePlayer() ?: return null
        val ui = c.uiState.value
        val t = c.playbackTimeline.value
        return linkedMapOf(
            "title" to ui.title,
            "show" to ui.contentName,
            "season" to ui.currentSeason,
            "episode" to ui.currentEpisode,
            "isPlaying" to ui.isPlaying,
            "isBuffering" to ui.isBuffering,
            "loading" to ui.showLoadingOverlay,
            "positionMs" to t.currentPosition,
            "durationMs" to t.duration,
            "source" to ui.currentStreamAddonName,
            "streamName" to ui.currentStreamName
        )
    }

    private fun player(): Map<String, Any?> {
        val c = activePlayer() ?: return mapOf("open" to false)
        val ui = c.uiState.value
        val t = c.playbackTimeline.value
        return linkedMapOf(
            "open" to true,
            "title" to ui.title,
            "show" to ui.contentName,
            "year" to ui.releaseYear,
            "type" to ui.contentType,
            "videoId" to ui.currentVideoId,
            "season" to ui.currentSeason,
            "episode" to ui.currentEpisode,
            "episodeTitle" to ui.currentEpisodeTitle,
            "isPlaying" to ui.isPlaying,
            "isBuffering" to ui.isBuffering,
            "ended" to ui.playbackEnded,
            "loadingOverlay" to ui.showLoadingOverlay,
            "loadingMessage" to ui.loadingMessage,
            "forkStatus" to ui.forkStatusMessage,
            "positionMs" to t.currentPosition,
            "durationMs" to t.duration,
            "bufferedMs" to t.bufferedPosition,
            "speed" to ui.playbackSpeed,
            "isHdrVideo" to ui.isHdrVideo,
            "stream" to linkedMapOf(
                "addon" to ui.currentStreamAddonName,
                "name" to ui.currentStreamName,
                "description" to ui.currentStreamDescription,
                "host" to host(ui.currentStreamUrl),
                "infoHash" to ui.currentStreamInfoHash,
                "fileIdx" to ui.currentStreamFileIdx
            ),
            "audioTracks" to ui.audioTracks.map(::track),
            "selectedAudio" to ui.selectedAudioTrackIndex,
            "subtitleTracks" to ui.subtitleTracks.map(::track),
            "selectedSubtitle" to ui.selectedSubtitleTrackIndex,
            "selectedAddonSubtitle" to ui.selectedAddonSubtitle?.let { mapOf("lang" to it.lang, "addon" to it.addonName) },
            "audioDelayMs" to ui.audioDelayMs,
            "subtitleDelayMs" to ui.subtitleDelayMs,
            "engine" to if (c.exoPlayer != null) "exoplayer" else "other",
            "exo" to onMain { exoSnapshot(c) }
        )
    }

    /** ExoPlayer must be read on its own (main) thread. */
    private fun exoSnapshot(c: PlayerRuntimeController): Map<String, Any?>? {
        val p = c.exoPlayer ?: return null
        val groups = p.currentTracks.groups.map { g ->
            linkedMapOf(
                "type" to when (g.type) {
                    C.TRACK_TYPE_VIDEO -> "video"
                    C.TRACK_TYPE_AUDIO -> "audio"
                    C.TRACK_TYPE_TEXT -> "text"
                    else -> g.type.toString()
                },
                "selected" to g.isSelected,
                "tracks" to (0 until g.length).map { i ->
                    format(g.getTrackFormat(i)) + mapOf(
                        "selected" to g.isTrackSelected(i),
                        "supported" to g.isTrackSupported(i)
                    )
                }
            )
        }
        return linkedMapOf(
            "state" to when (p.playbackState) {
                Player.STATE_IDLE -> "idle"
                Player.STATE_BUFFERING -> "buffering"
                Player.STATE_READY -> "ready"
                Player.STATE_ENDED -> "ended"
                else -> p.playbackState.toString()
            },
            "playWhenReady" to p.playWhenReady,
            "error" to p.playerError?.let { "${it.errorCodeName}: ${it.message}" },
            "video" to p.videoFormat?.let(::format),
            "audio" to p.audioFormat?.let(::format),
            "videoSize" to p.videoSize.let { "${it.width}x${it.height}" },
            "groups" to groups
        )
    }

    private fun format(f: Format): Map<String, Any?> = linkedMapOf(
        "id" to f.id,
        "mime" to f.sampleMimeType,
        "codecs" to f.codecs,
        "label" to f.label,
        "language" to f.language,
        "default" to ((f.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0),
        "forced" to ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0),
        "bitrate" to f.bitrate.takeIf { it != Format.NO_VALUE },
        "width" to f.width.takeIf { it != Format.NO_VALUE },
        "height" to f.height.takeIf { it != Format.NO_VALUE },
        "frameRate" to f.frameRate.takeIf { it > 0f },
        "colorTransfer" to f.colorInfo?.colorTransfer?.let(::transferName),
        "colorTransferSps" to f.hevcSpsColorTransfer()?.let(::transferName),
        "colorSpace" to f.colorInfo?.colorSpace?.takeIf { it != Format.NO_VALUE },
        "bitDepth" to f.colorInfo?.lumaBitdepth?.takeIf { it != Format.NO_VALUE },
        "channels" to f.channelCount.takeIf { it != Format.NO_VALUE },
        "sampleRate" to f.sampleRate.takeIf { it != Format.NO_VALUE }
    )

    private fun transferName(t: Int): String = when (t) {
        C.COLOR_TRANSFER_ST2084 -> "PQ (HDR10/DV)"
        C.COLOR_TRANSFER_HLG -> "HLG"
        C.COLOR_TRANSFER_SDR -> "SDR"
        C.COLOR_TRANSFER_LINEAR -> "linear"
        C.COLOR_TRANSFER_SRGB -> "sRGB"
        C.COLOR_TRANSFER_GAMMA_2_2 -> "gamma2.2"
        Format.NO_VALUE -> "unknown"
        else -> t.toString()
    }

    private fun track(t: TrackInfo): Map<String, Any?> = linkedMapOf(
        "index" to t.index,
        "name" to t.name,
        "language" to t.language,
        "codec" to t.codec,
        "channels" to t.channelCount,
        "sampleRate" to t.sampleRate,
        "forced" to t.isForced,
        "selected" to t.isSelected
    )

    private fun streamsSummary(): Map<String, Any?>? {
        val s = streamsRef?.get()?.uiState?.value ?: return null
        return linkedMapOf(
            "title" to s.title,
            "videoId" to s.videoId,
            "loading" to s.isLoading,
            "count" to s.allStreams.size,
            "autoPlayDecided" to s.autoPlayDecided,
            "autoPlay" to s.autoPlayStream?.let { "${it.addonName} · ${it.name ?: it.title}" }
        )
    }

    private fun streams(): Map<String, Any?> {
        val s = streamsRef?.get()?.uiState?.value ?: return mapOf("available" to false)
        return linkedMapOf(
            "available" to true,
            "onScreen" to (route?.contains("stream", ignoreCase = true) == true),
            "title" to s.title,
            "type" to s.contentType,
            "videoId" to s.videoId,
            "season" to s.season,
            "episode" to s.episode,
            "loading" to s.isLoading,
            "directAutoPlay" to s.isDirectAutoPlayFlow,
            "autoPlayDecided" to s.autoPlayDecided,
            "message" to s.directAutoPlayMessage,
            "error" to (s.error ?: s.playbackErrorMessage),
            "levels" to AutoPlayPriority.levels.value,
            "sources" to s.sourceChips.map {
                mapOf("name" to it.name, "status" to it.status.name, "level" to AutoPlayPriority.levels.value[it.name])
            },
            "autoPlay" to s.autoPlayStream?.let(::stream),
            "streams" to s.allStreams.map(::stream)
        )
    }

    private fun stream(st: Stream): Map<String, Any?> = linkedMapOf(
        "addon" to st.addonName,
        "level" to AutoPlayPriority.levels.value[st.addonName],
        "name" to st.name,
        "title" to st.title,
        "description" to st.description,
        "quality" to st.quality,
        "badges" to st.badges.map { it.name },
        "host" to host(st.url),
        "infoHash" to st.infoHash,
        "filename" to st.behaviorHints?.filename
    )

    private fun log(lines: Int, grep: String?): String {
        val n = lines.coerceIn(10, 5000)
        val raw = runCatching {
            val proc = ProcessBuilder("logcat", "-d", "-v", "time", "-t", maxOf(n * 20, 8000).toString())
                .redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().readText()
            proc.waitFor(3, TimeUnit.SECONDS)
            text
        }.getOrElse { return "logcat failed: ${it.message}" }
        val needle = grep?.takeIf { it.isNotBlank() }
        return raw.lineSequence()
            .filter { if (needle != null) it.contains(needle, ignoreCase = true) else it.contains("Fork") }
            .toList().takeLast(n).joinToString("\n")
    }

    // ---- helpers ----

    private fun host(url: String?): String? =
        url?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }

    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrNull()
        val out = AtomicReference<T?>(null)
        val latch = CountDownLatch(1)
        main.post {
            try { out.set(runCatching(block).getOrNull()) } finally { latch.countDown() }
        }
        latch.await(2, TimeUnit.SECONDS)
        return out.get()
    }

    private class Server : NanoHTTPD(PORT) {
        override fun serve(session: IHTTPSession): Response {
            val given = session.headers["x-token"] ?: session.parms["token"]
            if (given != token()) {
                return newFixedLengthResponse(Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "token required\n")
            }
            val path = session.uri.trimEnd('/')
            if (path == "/settings" || path.startsWith("/settings/") || path == "/prefs" || path.startsWith("/prefs/")) {
                return settingsRoute(session, path)
            }
            if (session.method != Method.GET) {
                return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "read-only\n")
            }
            return runCatching {
                when (path) {
                    "", "/state" -> json(state())
                    "/player" -> json(player())
                    "/streams" -> json(streams())
                    "/log" -> newFixedLengthResponse(
                        Response.Status.OK, "text/plain; charset=utf-8",
                        log(session.parms["lines"]?.toIntOrNull() ?: 300, session.parms["grep"]) + "\n"
                    )
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "endpoints: /state /player /streams /log /settings /prefs\n")
                }
            }.getOrElse {
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "error: ${it.message}\n")
            }
        }

        private fun settingsRoute(session: IHTTPSession, path: String): Response {
            val s = settings ?: return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "not ready\n")
            val reveal = session.parms["reveal"] == "1"
            val profile = session.parms["profile"]
            val isPrefs = path.startsWith("/prefs")
            val name = path.substringAfter(if (isPrefs) "/prefs" else "/settings").trim('/')
            return runCatching {
                when (session.method) {
                    Method.GET -> json(
                        when {
                            name.isEmpty() && isPrefs -> s.prefsIndex()
                            name.isEmpty() -> s.index()
                            isPrefs -> s.readPrefs(name, reveal)
                            else -> s.read(name, profile, reveal)
                        }
                    )
                    Method.POST -> {
                        if (name.isEmpty()) throw ForkSettingsCodec.WriteError("POST needs a store name")
                        val files = HashMap<String, String>()
                        session.parseBody(files)
                        val body = files["postData"] ?: throw ForkSettingsCodec.WriteError("empty body")
                        json(if (isPrefs) s.writePrefs(name, body) else s.write(name, profile, body))
                    }
                    else -> newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "GET or POST\n")
                }
            }.getOrElse {
                val status = if (it is ForkSettingsCodec.WriteError) Response.Status.BAD_REQUEST else Response.Status.INTERNAL_ERROR
                newFixedLengthResponse(status, "application/json; charset=utf-8", gson.toJson(mapOf("error" to it.message)) + "\n")
            }
        }

        private fun json(body: Any?): Response =
            newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", gson.toJson(body) + "\n")
    }
}
