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
                return readTracks(head, child.dataStart, end.toInt())
            }
            pos = end.takeIf { it < head.size }?.toInt() ?: return null
        }
        return null
    }

    /**
     * Matroska whose header runs past [head] (fonts attached before the media data): file position of the element
     * after the one that leaves [head]. Null when the first Cluster is already inside, or it is not Matroska.
     */
    fun mkvElementPastHead(head: ByteArray): Long? {
        val ebml = readElement(head, 0) ?: return null
        if (ebml.id != ID_EBML || ebml.size == null) return null
        val segment = readElement(head, ebml.dataStart + ebml.size.toInt()) ?: return null
        if (segment.id != ID_SEGMENT) return null
        var pos = segment.dataStart.toLong()
        while (pos < head.size) {
            val child = readElement(head, pos.toInt()) ?: return null
            if (child.id == ID_CLUSTER) return null
            pos = child.dataStart + (child.size ?: return null)
        }
        return pos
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

    private val MP4_PADDING = setOf("free", "skip", "wide")

    /**
     * MP4 whose box walk leaves [head] on a padding box (free/skip/wide; seen 25.7 MB of "free"
     * between ftyp and mdat): file position of the box after it, to read with a small range
     * request. Null when [head] already tells where the index is, or it is not that case.
     */
    fun mp4BoxPastHead(head: ByteArray): Long? {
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
            if (size < 8) return null
            lastType = type
            pos += size
        }
        return pos.takeIf { lastType in MP4_PADDING }
    }

    /** True for the MP4 padding boxes [mp4BoxPastHead] steps over. */
    fun isMp4Padding(type: String): Boolean = type in MP4_PADDING

    /** Type and size of the MP4 box whose header is [header] (8 or 16 bytes), null when it is not one. */
    fun mp4Box(header: ByteArray): Pair<String, Long>? {
        if (header.size < 8) return null
        val type = String(header, 4, 4, Charsets.ISO_8859_1)
        if (!type.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ' ' }) return null
        var size = readUInt(header, 0, 4)
        if (size == 1L) {
            if (header.size < 16) return null
            size = readUInt(header, 8, 8)
        }
        if (size < 8) return null
        return type to size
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
