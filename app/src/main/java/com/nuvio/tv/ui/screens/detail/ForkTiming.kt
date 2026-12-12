package com.nuvio.tv.ui.screens.detail

import android.os.SystemClock
import android.util.Log

/**
 * Fork: timing log for the detail page (logcat tag `ForkTiming`). Every line carries the
 * milliseconds since the detail page started loading, so one `logcat | grep ForkTiming`
 * shows where the time between opening a title and the ready check goes.
 */
internal object ForkTiming {
    private const val TAG = "ForkTiming"

    @Volatile
    private var t0: Long = SystemClock.elapsedRealtime()

    /** Starts a new timeline (the detail page begins loading a title). */
    fun reset(event: String) {
        t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "+0ms $event")
    }

    fun mark(event: String) {
        Log.i(TAG, "+${SystemClock.elapsedRealtime() - t0}ms $event")
    }
}
