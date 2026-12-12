package com.iptvapi.core

class StreamInf(val uri: String, val bandwidth: Long, val resolution: Pair<Int, Int>?, val frameRate: Double?)

class M3u8Segment(val uri: String, val duration: Double?)

class M3u8Playlist(val isEndList: Boolean, val playlists: List<StreamInf>, val segments: List<M3u8Segment>)

/**
 * Small M3U8 parser covering what upstream uses from the `m3u8` library:
 * variant playlists (`#EXT-X-STREAM-INF` with BANDWIDTH / RESOLUTION /
 * FRAME-RATE), media segments (`#EXTINF`) and `#EXT-X-ENDLIST`.
 */
object M3u8 {
    private fun attributes(text: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (m in Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").findAll(text)) {
            var value = m.groupValues[2].trim()
            if (value.startsWith("\"") && value.endsWith("\"") && value.length >= 2) value = value.substring(1, value.length - 1)
            map[m.groupValues[1].uppercase()] = value
        }
        return map
    }

    fun loads(content: String): M3u8Playlist {
        var isEndList = false
        val playlists = ArrayList<StreamInf>()
        val segments = ArrayList<M3u8Segment>()
        var pendingStream: Map<String, String>? = null
        var pendingDuration: Double? = null
        var pendingSegment = false
        for (rawLine in content.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    pendingStream = attributes(line.substring("#EXT-X-STREAM-INF:".length))
                } else if (line.startsWith("#EXTINF:")) {
                    val value = line.substring("#EXTINF:".length).substringBefore(',')
                    pendingDuration = value.trim().toDoubleOrNull()
                    pendingSegment = true
                } else if (line.startsWith("#EXT-X-ENDLIST")) {
                    isEndList = true
                }
                continue
            }
            if (pendingStream != null) {
                val attrs = pendingStream
                pendingStream = null
                val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                var resolution: Pair<Int, Int>? = null
                attrs["RESOLUTION"]?.let { res ->
                    val parts = res.lowercase().split('x')
                    if (parts.size == 2) {
                        val w = parts[0].trim().toIntOrNull()
                        val h = parts[1].trim().toIntOrNull()
                        if (w != null && h != null) resolution = w to h
                    }
                }
                val frameRate = attrs["FRAME-RATE"]?.toDoubleOrNull()
                playlists.add(StreamInf(line, bandwidth, resolution, frameRate))
            } else {
                segments.add(M3u8Segment(line, if (pendingSegment) pendingDuration else null))
            }
            pendingSegment = false
            pendingDuration = null
        }
        return M3u8Playlist(isEndList, playlists, segments)
    }
}

object SpeedConstants {
    val M3U8_HEADERS = listOf("application/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl", "audio/x-mpegurl")
    const val DEFAULT_IPV6_DELAY = 0.1
    const val DEFAULT_IPV6_RESOLUTION = "1920x1080"

    val AD_FILTER_KEYWORDS = listOf(
        "no_signal", "nosignal", "no-signal", "signal_offline", "no_video", "novideo", "advertisement", "advert",
        "placeholder", "default_video", "cctv_off", "/ad/", "/ads/"
    )
    const val AD_MAX_LOOP_DURATION = 90.0
    const val SEGMENT_SAMPLE_LIMIT = 2

    fun isM3u8ContentType(contentType: String?): Boolean {
        if (contentType.isNullOrEmpty()) return false
        val lower = contentType.lowercase()
        return M3U8_HEADERS.any { it in lower }
    }

    /** Upstream `is_ad_playlist`: ad keywords in URLs, or a short looping (ENDLIST) playlist. */
    fun isAdPlaylist(playlist: M3u8Playlist, baseUrl: String): Boolean {
        val segments = playlist.segments
        if (segments.isEmpty()) return false
        val haystack = (baseUrl + " " + segments.joinToString(" ") { it.uri }).lowercase()
        if (AD_FILTER_KEYWORDS.any { it in haystack }) return true
        if (playlist.isEndList) {
            val total = segments.sumOf { it.duration ?: 0.0 }
            if (total > 0 && total <= AD_MAX_LOOP_DURATION) return true
        }
        return false
    }
}
