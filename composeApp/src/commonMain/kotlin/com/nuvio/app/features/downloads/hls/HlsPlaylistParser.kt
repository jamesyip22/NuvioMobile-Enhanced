package com.nuvio.app.features.downloads.hls

import com.nuvio.app.features.downloads.DownloadPreferredResolution

/**
 * Parses HLS master and media playlists.
 *
 * All URI resolution is relative to [baseUrl].
 */
internal object HlsPlaylistParser {

    private val RESOLUTION_REGEX = Regex("""(\d+)x(\d+)""")
    private val ATTR_REGEX = Regex("""([A-Z0-9\-]+)=("(?:[^"\\]|\\.)*"|[^,"]*)""")

    // -------------------------------------------------------------------------
    // Master playlist
    // -------------------------------------------------------------------------

    /**
     * Parses a master playlist and selects the best variant matching [preferredResolution].
     *
     * Selection strategy:
     *  1. Filter variants whose resolution height is ≤ preferred resolution (best-quality within cap).
     *  2. Among those, pick the highest-bandwidth variant.
     *  3. If no variant fits within the cap, fall back to the highest-bandwidth variant overall.
     *
     * @throws HlsParseException if no valid variant is found.
     */
    fun parseMaster(content: String, baseUrl: String, preferredResolution: DownloadPreferredResolution): HlsMasterResult {
        data class Variant(val bandwidth: Long, val resolution: Int?, val uri: String, val audioGroup: String?)

        val variants = mutableListOf<Variant>()
        val audioGroupUris = mutableMapOf<String, String>()  // group-id -> URI
        val defaultAudioGroups = mutableSetOf<String>()

        val lines = content.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = parseAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
                val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                val resolution = attrs["RESOLUTION"]
                    ?.let { RESOLUTION_REGEX.find(it)?.groupValues?.get(2)?.toIntOrNull() }
                val audioGroup = attrs["AUDIO"]?.trim('"')
                val variantUri = lines.getOrNull(i + 1)?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.startsWith("#") }
                if (variantUri != null) {
                    variants += Variant(bandwidth, resolution, resolveUri(variantUri, baseUrl), audioGroup)
                }
                i += 2
                continue
            }
            if (line.startsWith("#EXT-X-MEDIA:")) {
                val attrs = parseAttributes(line.removePrefix("#EXT-X-MEDIA:"))
                val type = attrs["TYPE"]
                val groupId = attrs["GROUP-ID"]?.trim('"')
                val uri = attrs["URI"]?.trim('"')
                if (type == "AUDIO" && groupId != null && uri != null) {
                    val isDefault = attrs["DEFAULT"]?.equals("YES", ignoreCase = true) == true
                    if (isDefault || (groupId !in defaultAudioGroups && groupId !in audioGroupUris)) {
                        audioGroupUris[groupId] = resolveUri(uri, baseUrl)
                        if (isDefault) defaultAudioGroups += groupId
                    }
                }
            }
            i++
        }

        if (variants.isEmpty()) throw HlsParseException("No variants found in master playlist")

        // Try to select a variant within the preferred-resolution cap.
        val cap = preferredResolution.resolution
        val withinCap = variants.filter { it.resolution == null || it.resolution <= cap }
        val selected = (withinCap.ifEmpty { variants }).maxByOrNull { it.bandwidth }
            ?: throw HlsParseException("No variants found in master playlist")

        val audioUrl = selected.audioGroup?.let { audioGroupUris[it] }
        return HlsMasterResult(variantUrl = selected.uri, audioUrl = audioUrl)
    }

    // -------------------------------------------------------------------------
    // Media playlist
    // -------------------------------------------------------------------------

    /**
     * Parses a media playlist.
     *
     * @throws HlsParseException if the playlist is a live stream (no `#EXT-X-ENDLIST`) or malformed.
     */
    fun parseMedia(content: String, baseUrl: String): HlsMediaPlaylist {
        if (!content.contains("#EXT-X-ENDLIST")) {
            throw HlsParseException("Live HLS streams cannot be downloaded. Only VOD streams with #EXT-X-ENDLIST are supported.")
        }

        val segments = mutableListOf<HlsSegment>()
        var currentKey: HlsEncryptionKey? = null
        var currentExtInf: Double? = null
        var currentByteRange: LongRange? = null
        var nextByteRangeStart: Long = 0L
        var totalDuration = 0.0
        var mediaSequence = 0L

        // EXT-X-MAP (init segment) – there may be one per key change, but typically just one
        var initSegment: HlsSegment? = null

        val lines = content.lines()
        for (line in lines) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequence = trimmed.removePrefix("#EXT-X-MEDIA-SEQUENCE:").trim().toLongOrNull() ?: 0L
                }
                trimmed.startsWith("#EXTINF:") -> {
                    val durationStr = trimmed.removePrefix("#EXTINF:").substringBefore(',').trim()
                    currentExtInf = durationStr.toDoubleOrNull()
                        ?: throw HlsParseException("Invalid #EXTINF duration: $durationStr")
                }
                trimmed.startsWith("#EXT-X-BYTERANGE:") -> {
                    currentByteRange = parseByteRange(trimmed.removePrefix("#EXT-X-BYTERANGE:").trim(), nextByteRangeStart)
                    nextByteRangeStart = currentByteRange.last + 1
                }
                trimmed.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(trimmed.removePrefix("#EXT-X-KEY:"))
                    val method = attrs["METHOD"]
                    currentKey = when (method) {
                        "NONE" -> null
                        "AES-128" -> {
                            val keyUri = attrs["URI"]?.trim('"')
                                ?: throw HlsParseException("AES-128 key missing URI")
                            val ivHex = attrs["IV"]?.removePrefix("0x")?.removePrefix("0X")
                            val iv = ivHex?.hexToByteArray()
                            HlsEncryptionKey(keyUri = resolveUri(keyUri, baseUrl), iv = iv)
                        }
                        else -> throw HlsParseException("Unsupported HLS encryption method: $method")
                    }
                }
                trimmed.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(trimmed.removePrefix("#EXT-X-MAP:"))
                    val uri = attrs["URI"]?.trim('"')
                        ?: throw HlsParseException("#EXT-X-MAP missing URI")
                    val byteRange = attrs["BYTERANGE"]?.let { parseByteRange(it, 0L) }
                    initSegment = HlsSegment(
                        uri = resolveUri(uri, baseUrl),
                        durationSeconds = 0.0,
                        byteRange = byteRange,
                        encryptionKey = currentKey,
                        isInitSegment = true,
                    )
                }
                !trimmed.startsWith("#") && trimmed.isNotEmpty() -> {
                    val duration = currentExtInf
                        ?: throw HlsParseException("Segment URI without preceding #EXTINF: $trimmed")
                    segments += HlsSegment(
                        uri = resolveUri(trimmed, baseUrl),
                        durationSeconds = duration,
                        byteRange = currentByteRange,
                        encryptionKey = currentKey,
                    )
                    totalDuration += duration
                    mediaSequence++
                    currentExtInf = null
                    currentByteRange = null
                }
            }
        }

        if (segments.isEmpty()) throw HlsParseException("Media playlist has no segments")

        // Prepend init segment so segment index 0 is always the init segment (if present).
        val allSegments = buildList {
            initSegment?.let { add(it) }
            addAll(segments)
        }

        return HlsMediaPlaylist(
            baseUrl = baseUrl,
            segments = allSegments,
            totalDurationSeconds = totalDuration,
        )
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Resolves [uri] against [baseUrl]. */
    internal fun resolveUri(uri: String, baseUrl: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        if (uri.startsWith("//")) {
            val scheme = baseUrl.substringBefore("://", "https")
            return "$scheme:$uri"
        }
        if (uri.startsWith("/")) {
            val schemeEnd = baseUrl.indexOf("://")
            if (schemeEnd >= 0) {
                val pathStart = baseUrl.indexOf('/', schemeEnd + 3)
                val origin = if (pathStart >= 0) baseUrl.substring(0, pathStart) else baseUrl
                return "$origin$uri"
            }
        }
        val base = baseUrl.substringBeforeLast('/')
        return "$base/$uri"
    }

    /**
     * Parses a comma-separated attribute list like `KEY=value,KEY2="value2"`.
     */
    internal fun parseAttributes(attrs: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (match in ATTR_REGEX.findAll(attrs)) {
            result[match.groupValues[1]] = match.groupValues[2]
        }
        return result
    }

    /**
     * Parses an HLS byte-range like `1234@5678` or `1234` (using [continuationStart] when no `@`).
     */
    private fun parseByteRange(raw: String, continuationStart: Long): LongRange {
        val parts = raw.split('@')
        val length = parts[0].toLongOrNull()
            ?: throw HlsParseException("Invalid byte-range length: ${parts[0]}")
        val start = if (parts.size >= 2) parts[1].toLongOrNull()
            ?: throw HlsParseException("Invalid byte-range start: ${parts[1]}")
        else continuationStart
        return start until (start + length)
    }

    private fun String.hexToByteArray(): ByteArray {
        val hex = if (length % 2 != 0) "0$this" else this
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

internal class HlsParseException(message: String) : Exception(message)
