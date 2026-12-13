package com.nuvio.tv.ui.screens.stream

import android.os.SystemClock
import android.util.Log

/**
 * Fork (sonnysini): diagnostics of the stream screen's autoplay (tag "ForkStream"), with times
 * from the moment the screen started loading sources. Log only, nothing changes on screen.
 */
internal object ForkStreamLog {
    private const val TAG = "ForkStream"

    @Volatile
    private var t0: Long = SystemClock.elapsedRealtime()

    fun start(event: String) {
        t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "+0ms $event")
    }

    fun mark(event: String) {
        Log.i(TAG, "+${SystemClock.elapsedRealtime() - t0}ms $event")
    }

    fun host(url: String?): String =
        url?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() } ?: "none"
}
