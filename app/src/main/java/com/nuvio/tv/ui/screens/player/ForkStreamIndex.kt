package com.nuvio.tv.ui.screens.player

/**
 * Fork: finds where the index of a stream starts, from the first bytes of the file: the Matroska
 * Cues, or the MP4 moov written after the media data.
 *
 * Big remuxes keep an index of 10-20 MB at the end of the file. The player reads it before the
 * first frame, so the prewarm keeps exactly that range in memory instead of a fixed 6 MB tail.
 * Pure Kotlin so it can be unit tested.
 */
internal object ForkStreamIndex {
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_CUES = 0x1C53BB6BL
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_IETF = 0x22B59DL
    private const val ID_NAME = 0x536EL
    private const val ID_FLAG_FORCED = 0x55AAL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_CODEC_ID = 0x86L
    private const val ID_VIDEO = 0xE0L
    private const val ID_PIXEL_WIDTH = 0xB0L
    private const val ID_PIXEL_HEIGHT = 0xBAL
    private const val ID_COLOUR = 0x55B0L
    private const val ID_BITS_PER_CHANNEL = 0x55B2L
    private const val ID_TRANSFER = 0x55BAL
    private const val ID_AUDIO = 0xE1L
    private const val ID_CHANNELS = 0x9FL
    private const val ID_BLOCK_ADDITION_MAPPING = 0x41E4L
    private const val ID_BLOCK_ADD_ID_TYPE = 0x41E7L
    private const val DV_CONFIG = 0x64766343L // "dvcC"
    private const val DV_CONFIG_EL = 0x64767643L // "dvvC"
    private const val TRANSFER_PQ = 16L
    private const val TRANSFER_HLG = 18L
    // ITU-T H.273 transfer characteristics of SDR video (BT.709, BT.601, BT.2020 10/12-bit).
    private val SDR_TRANSFERS = setOf(1L, 6L, 14L, 15L)
    private const val TRACK_VIDEO = 1L
    private const val TRACK_AUDIO = 2L
    private const val TRACK_SUBTITLE = 17L

    /** Audio and subtitle tracks of a Matroska file, read from its first bytes. */
    data class HeadTracks(val audio: List<TrackInfo>, val subtitles: List<TrackInfo>)

    /**
     * The Matroska Tracks element, when it lies entirely in [head] (it sits right after the header
     * in almost every file: measured 1.6-15 KB on 16 real files out of 17). Null when [head] is not
     * Matroska, the element is cut off or comes after the first Cluster.
     */
    fun mkvTracks(head: ByteArray): HeadTracks? {
        val range = tracksRange(head) ?: return null
        return readTracks(head, range.first, range.last + 1)
    }

    /**
     * What the header of a Matroska file says about its video and audio, for the badges of a
     * prepared link. [trustRange]: the header said HDR/HLG/Dolby Vision or plain SDR; false when
     * it is silent (no Colour element), then the HDR badge has to come from the file name.
     */
    data class HeadMedia(val info: PlayerMediaInfo, val trustRange: Boolean, val sdr: Boolean)

    /** Null when [head] is not Matroska or its Tracks element is not entirely in [head]. */
    fun mkvMedia(head: ByteArray): HeadMedia? {
        val range = tracksRange(head) ?: return null
        val end = range.last + 1
        var video: VideoTrack? = null
        val audios = mutableListOf<AudioTrack>()
        var pos = range.first
        while (pos < end) {
            val entry = readElement(head, pos) ?: return null
            val entryEnd = entry.dataStart + (entry.size?.toInt() ?: return null)
            if (entryEnd > end) return null
            if (entry.id == ID_TRACK_ENTRY) {
                var type = 0L
                var codec = ""
                var language = "eng"
                var ietf: String? = null
                var width: Int? = null
                var height: Int? = null
                var transfer: Long? = null
                var bits: Int? = null
                var channels: Int? = null
                var dolbyVision = false
                children(head, entry.dataStart, entryEnd) { id, start, size ->
                    when (id) {
                        ID_TRACK_TYPE -> type = readUInt(head, start, size)
                        ID_CODEC_ID -> codec = readString(head, start, size)
                        ID_LANGUAGE -> language = readString(head, start, size)
                        ID_LANGUAGE_IETF -> ietf = readString(head, start, size)
                        ID_VIDEO -> children(head, start, start + size) { vid, vStart, vSize ->
                            when (vid) {
                                ID_PIXEL_WIDTH -> width = readUInt(head, vStart, vSize).toInt()
                                ID_PIXEL_HEIGHT -> height = readUInt(head, vStart, vSize).toInt()
                                ID_COLOUR -> children(head, vStart, vStart + vSize) { cid, cStart, cSize ->
                                    when (cid) {
                                        ID_TRANSFER -> transfer = readUInt(head, cStart, cSize)
                                        ID_BITS_PER_CHANNEL -> bits = readUInt(head, cStart, cSize).toInt()
                                    }
                                }
                            }
                        }
                        ID_AUDIO -> children(head, start, start + size) { aid, aStart, aSize ->
                            if (aid == ID_CHANNELS) channels = readUInt(head, aStart, aSize).toInt()
                        }
                        ID_BLOCK_ADDITION_MAPPING -> children(head, start, start + size) { mid, mStart, mSize ->
                            if (mid == ID_BLOCK_ADD_ID_TYPE) {
                                val kind = readUInt(head, mStart, mSize)
                                if (kind == DV_CONFIG || kind == DV_CONFIG_EL) dolbyVision = true
                            }
                        }
                    }
                }
                when (type) {
                    TRACK_VIDEO -> if (video == null) {
                        video = VideoTrack(codec, width, height, transfer, bits, dolbyVision)
                    }
                    TRACK_AUDIO -> audios += AudioTrack(codec, channels, ietf?.takeIf { it.isNotBlank() } ?: language)
                }
            }
            pos = entryEnd
        }
        val v = video ?: return null
        // The player picks the Italian track when there is one (ForkLang): read that one.
        val audio = audios.firstOrNull { it.language.lowercase().let { l -> l == "ita" || l == "it" || l.startsWith("it-") } }
            ?: audios.firstOrNull()
        val hdr = buildList {
            if (v.dolbyVision) add("DV")
            when (v.transfer) {
                TRANSFER_PQ -> add("HDR10")
                TRANSFER_HLG -> add("HLG")
            }
        }
        val sdr = hdr.isEmpty() && v.transfer?.let { it in SDR_TRANSFERS } == true
        val info = PlayerMediaInfo(
            videoCodec = when (v.codec) {
                "V_MPEGH/ISO/HEVC" -> "HEVC"
                "V_MPEG4/ISO/AVC" -> "AVC"
                "V_AV1" -> "AV1"
                else -> null
            },
            videoWidth = v.width?.takeIf { it > 0 },
            videoHeight = v.height?.takeIf { it > 0 },
            audioCodec = audio?.let { audioLabel(it.codec) },
            audioChannels = audio?.channels?.takeIf { it > 0 && audioLabel(audio.codec) != null },
            hdr = hdr,
            bitDepth = v.bits?.takeIf { it > 0 }
        )
        return HeadMedia(info, trustRange = hdr.isNotEmpty() || sdr, sdr = sdr)
    }

    /**
     * Badge texts of [media], like the player's decoder text (playbackMatchText), refined with the
     * details only the file name tells (Atmos, DTS-HD MA, HDR10+). Video and audio are separate
     * texts: some pack rules look at the whole text (the minimalist DD+ rule refuses any "DV").
     */
    fun headerBadgeTexts(media: HeadMedia, metadata: List<String>): List<String> {
        val info = media.info
        val video = playbackMatchText(info.copy(audioCodec = null, audioProfiles = emptyList(), audioChannels = null), emptyList())
            .let { if (media.sdr) "$it SDR".trim() else it }
        val audio = playbackMatchText(
            PlayerMediaInfo(audioCodec = info.audioCodec, audioProfiles = info.audioProfiles, audioChannels = info.audioChannels),
            emptyList()
        )
        return listOf(refinePlaybackText(video, metadata), refinePlaybackText(audio, metadata))
            .map { it.trim() }
            .filter { it.isNotBlank() }
    }

    /**
     * Audio label for playbackMatchText. DTS is left out: A_DTS covers DTS, DTS-HD and DTS-HD MA, so
     * the header would hide the finer badge the file name gives.
     */
    private fun audioLabel(codecId: String): String? = when {
        codecId == "A_EAC3" -> "E-AC-3"
        codecId == "A_AC3" -> "AC-3"
        codecId == "A_TRUEHD" -> "TrueHD"
        codecId == "A_AAC" || codecId.startsWith("A_AAC/") -> "AAC"
        codecId == "A_OPUS" -> "Opus"
        codecId == "A_FLAC" -> "FLAC"
        else -> null
    }

    private class VideoTrack(
        val codec: String,
        val width: Int?,
        val height: Int?,
        val transfer: Long?,
        val bits: Int?,
        val dolbyVision: Boolean
    )

    private class AudioTrack(val codec: String, val channels: Int?, val language: String)

    /** Calls [block] for each child element of [start, end); stops at the first broken one. */
    private inline fun children(buf: ByteArray, start: Int, end: Int, block: (Long, Int, Int) -> Unit) {
        var p = start
        while (p < end) {
            val field = readElement(buf, p) ?: return
            val size = field.size?.toInt() ?: return
            if (field.dataStart + size > end) return
            block(field.id, field.dataStart, size)
            p = field.dataStart + size
        }
    }

    /** Byte range of the Matroska Tracks element content, when it lies entirely in [head]. */
    private fun tracksRange(head: ByteArray): IntRange? {
        val ebml = readElement(head, 0) ?: return null
        if (ebml.id != ID_EBML || ebml.size == null) return null
        val segment = readElement(head, ebml.dataStart + ebml.size.toInt()) ?: return null
        if (segment.id != ID_SEGMENT) return null
        var pos = segment.dataStart
        while (pos < head.size) {
            val child = readElement(head, pos) ?: return null
            if (child.id == ID_CLUSTER) return null
            val size = child.size ?: return null
            val end = child.dataStart + size
            if (child.id == ID_TRACKS) {
                if (end > head.size) return null
                return child.dataStart until end.toInt()
            }
            pos = end.takeIf { it < head.size }?.toInt() ?: return null
        }
        return null
    }

    private fun readTracks(head: ByteArray, start: Int, end: Int): HeadTracks? {
        val audio = mutableListOf<TrackInfo>()
        val subtitles = mutableListOf<TrackInfo>()
        var pos = start
        while (pos < end) {
            val entry = readElement(head, pos) ?: return null
            val size = entry.size?.toInt() ?: return null
            val entryEnd = entry.dataStart + size
            if (entryEnd > end) return null
            if (entry.id == ID_TRACK_ENTRY) {
                var type = 0L
                var language = "eng" // Matroska default when the element is missing
                var ietf: String? = null
                var name = ""
                var forced = false
                var p = entry.dataStart
                while (p < entryEnd) {
                    val field = readElement(head, p) ?: return null
                    val fieldSize = field.size?.toInt() ?: return null
                    if (field.dataStart + fieldSize > entryEnd) return null
                    when (field.id) {
                        ID_TRACK_TYPE -> type = readUInt(head, field.dataStart, fieldSize)
                        ID_LANGUAGE -> language = readString(head, field.dataStart, fieldSize)
                        ID_LANGUAGE_IETF -> ietf = readString(head, field.dataStart, fieldSize)
                        ID_NAME -> name = String(head, field.dataStart, fieldSize, Charsets.UTF_8)
                        ID_FLAG_FORCED -> forced = readUInt(head, field.dataStart, fieldSize) != 0L
                    }
                    p = field.dataStart + fieldSize
                }
                val lang = ietf?.takeIf { it.isNotBlank() } ?: language
                when (type) {
                    TRACK_AUDIO -> audio += TrackInfo(audio.size, name, lang)
                    TRACK_SUBTITLE -> subtitles += TrackInfo(subtitles.size, name, lang, isForced = forced)
                }
            }
            pos = entryEnd
        }
        return HeadTracks(audio, subtitles)
    }

    private fun readString(buf: ByteArray, pos: Int, size: Int): String =
        String(buf, pos, size, Charsets.ISO_8859_1).trimEnd('\u0000').trim()

    /** Absolute file position of the index, or null when [head] does not tell it. */
    fun indexPosition(head: ByteArray): Long? = cuesPosition(head) ?: moovPosition(head)

    /**
     * MP4: walks the top-level boxes. When the box that starts past [head] follows the media data
     * (mdat), that is where the moov is. A moov inside [head] (fast start) needs no tail: null.
     */
    fun moovPosition(head: ByteArray): Long? {
        if (head.size < 8 || String(head, 4, 4, Charsets.ISO_8859_1) != "ftyp") return null
        var pos = 0L
        var lastType = ""
        while (pos + 8 <= head.size) {
            val p = pos.toInt()
            val type = String(head, p + 4, 4, Charsets.ISO_8859_1)
            if (type == "moov") return null
            var size = readUInt(head, p, 4)
            if (size == 1L) {
                if (p + 16 > head.size) return null
                size = readUInt(head, p + 8, 8)
            }
            if (size < 8) return null // 0 = box runs to the end of the file
            lastType = type
            pos += size
        }
        return pos.takeIf { lastType == "mdat" }
    }

    /** Absolute file position of the Matroska Cues element, or null when [head] does not tell it. */
    fun cuesPosition(head: ByteArray): Long? {
        var pos = 0
        val ebml = readElement(head, pos) ?: return null
        if (ebml.id != ID_EBML || ebml.size == null) return null
        pos = ebml.dataStart + ebml.size.toInt()
        val segment = readElement(head, pos) ?: return null
        if (segment.id != ID_SEGMENT) return null
        val segmentDataStart = segment.dataStart.toLong()
        // The SeekHead is normally the first child of the Segment (sometimes after a Void).
        pos = segment.dataStart
        repeat(4) {
            val child = readElement(head, pos) ?: return null
            val size = child.size ?: return null
            if (child.id == ID_SEEK_HEAD) {
                val end = minOf(head.size.toLong(), child.dataStart + size).toInt()
                return seekHeadCues(head, child.dataStart, end)?.let { segmentDataStart + it }
            }
            pos = (child.dataStart + size).takeIf { it < head.size }?.toInt() ?: return null
        }
        return null
    }

    private fun seekHeadCues(head: ByteArray, start: Int, end: Int): Long? {
        var pos = start
        while (pos < end) {
            val seek = readElement(head, pos) ?: return null
            val size = seek.size?.toInt() ?: return null
            if (seek.id == ID_SEEK) {
                var id: Long? = null
                var position: Long? = null
                var p = seek.dataStart
                val seekEnd = minOf(end, seek.dataStart + size)
                while (p < seekEnd) {
                    val field = readElement(head, p) ?: break
                    val fieldSize = field.size?.toInt() ?: break
                    if (field.dataStart + fieldSize > head.size) break
                    val value = readUInt(head, field.dataStart, fieldSize)
                    when (field.id) {
                        ID_SEEK_ID -> id = value
                        ID_SEEK_POSITION -> position = value
                    }
                    p = field.dataStart + fieldSize
                }
                if (id == ID_CUES && position != null) return position
            }
            pos = seek.dataStart + size
        }
        return null
    }

    private class Element(val id: Long, val size: Long?, val dataStart: Int)

    /** EBML element header at [pos]; size null = unknown size. */
    private fun readElement(buf: ByteArray, pos: Int): Element? {
        val id = readVint(buf, pos, keepMarker = true) ?: return null
        val size = readVint(buf, pos + id.second, keepMarker = false) ?: return null
        val allOnes = (1L shl (7 * size.second)) - 1
        return Element(id.first, size.first.takeIf { it != allOnes }, pos + id.second + size.second)
    }

    /** (value, length) of the variable-length integer at [pos]. */
    private fun readVint(buf: ByteArray, pos: Int, keepMarker: Boolean): Pair<Long, Int>? {
        if (pos >= buf.size) return null
        val first = buf[pos].toInt() and 0xFF
        if (first == 0) return null
        val length = Integer.numberOfLeadingZeros(first) - 23
        if (length > 8 || pos + length > buf.size) return null
        var value = if (keepMarker) first.toLong() else (first and (0xFF shr length)).toLong()
        for (i in 1 until length) value = (value shl 8) or (buf[pos + i].toLong() and 0xFF)
        return value to length
    }

    private fun readUInt(buf: ByteArray, pos: Int, size: Int): Long {
        var value = 0L
        for (i in 0 until minOf(size, 8)) value = (value shl 8) or (buf[pos + i].toLong() and 0xFF)
        return value
    }
}
