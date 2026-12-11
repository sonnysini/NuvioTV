package com.nuvio.tv.core.player

import android.media.MediaCodecList
import android.util.Log
import com.nuvio.tv.domain.model.Stream

/**
 * Fork (sonnysini): autoplay skips 4K sources on devices whose video decoders stop at 1080p.
 *
 * Small projectors and cheap sticks (e.g. Amlogic chips limited to 1920x1080) cannot open a 2160p
 * file at all: ExoPlayer fails with NO_EXCEEDS_CAPABILITIES and nothing plays. The check is made on
 * the device itself, so no setting is needed and nothing syncs to the other devices of the account.
 * When every source is 4K the list is left untouched, so the old behaviour (and the error) stays.
 */
object ForkDeviceVideoCaps {
    private const val TAG = "ForkVideoCaps"
    private const val UHD_WIDTH = 3840

    private val uhdTag = Regex("(?<![a-z0-9])(2160p?|4k|uhd)(?![a-z0-9])", RegexOption.IGNORE_CASE)

    /** Overridable in tests; null means "not measured yet". */
    @Volatile
    internal var canDecodeUhdOverride: Boolean? = null

    private val canDecodeUhd: Boolean by lazy { measureCanDecodeUhd() }

    fun canDecodeUhd(): Boolean = canDecodeUhdOverride ?: canDecodeUhd

    fun isUhd(stream: Stream): Boolean {
        val text = buildString {
            append(stream.name.orEmpty()).append(' ')
            append(stream.title.orEmpty()).append(' ')
            append(stream.description.orEmpty()).append(' ')
            append(stream.behaviorHints?.filename.orEmpty())
        }
        return uhdTag.containsMatchIn(text)
    }

    /** True when the texts describe a 4K file and this device cannot decode 4K (e.g. a kept "last link"). */
    fun isUndecodableUhd(vararg texts: String?): Boolean =
        !canDecodeUhd() && uhdTag.containsMatchIn(texts.filterNotNull().joinToString(" "))

    /** Drops 4K streams when this device cannot decode them, unless that would leave nothing. */
    fun filterDecodable(streams: List<Stream>): List<Stream> {
        if (streams.isEmpty() || canDecodeUhd()) return streams
        val decodable = streams.filterNot { isUhd(it) }
        return decodable.ifEmpty { streams }
    }

    private fun measureCanDecodeUhd(): Boolean = runCatching {
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        val uhd = listOf("video/hevc", "video/avc", "video/x-vnd.on2.vp9", "video/av01").any { mime ->
            decoders.any { info ->
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    runCatching {
                        info.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(UHD_WIDTH, 2160) == true
                    }.getOrDefault(false)
            }
        }
        Log.i(TAG, "canDecodeUhd=$uhd")
        uhd
    }.getOrDefault(true)
}
