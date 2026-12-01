package com.nuvio.app.features.downloads.hls

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Platform-provided interface for fetching raw bytes of a URL segment. */
internal interface HlsSegmentFetcher {
    /**
     * Fetches [url] with optional [headers] and optional [byteRange].
     * Returns the raw (possibly encrypted) bytes.
     * @throws Exception on HTTP error or IO failure.
     */
    suspend fun fetch(
        url: String,
        headers: Map<String, String>,
        byteRange: LongRange? = null,
    ): ByteArray
}

/** Platform-provided interface for decrypting AES-128-CBC data. */
internal interface HlsAesCipher {
    /**
     * Decrypts [data] using [key] and [iv].
     * Key is always 16 bytes; IV is always 16 bytes.
     */
    fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray
}

/** Platform-provided output sink for sequential segment assembly. */
internal interface HlsOutputSink : AutoCloseable {
    /** Number of bytes already written (supports append / resume). */
    fun length(): Long

    /**
     * Opens the sink for writing. [append] = true continues from [length]; false truncates.
     */
    fun open(append: Boolean): HlsOutputStream
}

internal interface HlsOutputStream : AutoCloseable {
    fun write(data: ByteArray)
    fun flush()
}

/** Checkpoint that records which segments are already written so we can resume. */
internal interface HlsCheckpointStore {
    fun load(fileName: String): HlsCheckpoint?
    fun save(fileName: String, checkpoint: HlsCheckpoint)
    fun delete(fileName: String)
}

/**
 * Progress callback for HLS downloads.
 * @param completedSegments Number of non-init segments fully written.
 * @param totalSegments Total number of non-init segments.
 * @param downloadedBytes Cumulative bytes written.
 */
typealias HlsProgressCallback = (completedSegments: Int, totalSegments: Int, downloadedBytes: Long) -> Unit

/**
 * Orchestrates an HLS download:
 *  1. Fetches & parses master/media playlists.
 *  2. Resumes from [HlsCheckpointStore] if available.
 *  3. Downloads, decrypts, and assembles segments in order.
 *
 * Concurrency is bounded to [maxConcurrentSegments] simultaneous in-flight fetches,
 * but writes happen in strict sequential order so the output file is always contiguous.
 *
 * @param sourceUrl The .m3u8 URL (master or media playlist).
 * @param headers Request headers forwarded to playlist, key, and segment requests.
 * @param fileName Base file name used for checkpoint storage.
 * @param sink Output sink (`.part` file or SAF document).
 * @param fetcher Platform HTTP fetcher.
 * @param aesCipher Platform AES-128-CBC decryptor.
 * @param checkpointStore Persistent checkpoint storage.
 * @param preferredResolution Preferred download resolution for master playlist selection.
 * @param maxConcurrentSegments Bounded concurrency for segment fetch (default 3).
 * @param onProgress Called approximately every 500 ms (or on each segment completion).
 * @param onPlaylistResolved Called once the variant URL is determined (may differ from [sourceUrl]).
 */
internal suspend fun runHlsDownload(
    sourceUrl: String,
    headers: Map<String, String>,
    fileName: String,
    sink: HlsOutputSink,
    fetcher: HlsSegmentFetcher,
    aesCipher: HlsAesCipher,
    checkpointStore: HlsCheckpointStore,
    preferredResolution: com.nuvio.app.features.downloads.DownloadPreferredResolution,
    maxConcurrentSegments: Int = 3,
    onProgress: HlsProgressCallback,
    onPlaylistResolved: (variantUrl: String) -> Unit = {},
    audioSink: HlsOutputSink? = null,
) {
    // ---- Step 1: Resolve the variant URL (master → media, or already a media playlist) ----
    val masterContent = fetcher.fetch(sourceUrl, headers)
    val masterText = masterContent.decodeToString()

    val variantUrl: String
    val audioUrl: String?
    if (masterText.contains("#EXT-X-STREAM-INF")) {
        val masterResult = HlsPlaylistParser.parseMaster(masterText, sourceUrl, preferredResolution)
        variantUrl = masterResult.variantUrl
        audioUrl = masterResult.audioUrl
    } else {
        variantUrl = sourceUrl
        audioUrl = null
    }
    onPlaylistResolved(variantUrl)

    // ---- Step 2: Fetch and parse the media playlist(s) ----
    val videoPlaylist = HlsPlaylistParser.parseMedia(fetcher.fetch(variantUrl, headers).decodeToString(), variantUrl)
    val audioPlaylist = if (audioUrl != null && audioSink != null) {
        HlsPlaylistParser.parseMedia(fetcher.fetch(audioUrl, headers).decodeToString(), audioUrl)
    } else {
        null
    }

    val totalVideoSegments = videoPlaylist.segments.count { !it.isInitSegment }
    val totalAudioSegments = audioPlaylist?.segments?.count { !it.isInitSegment } ?: 0
    val totalCombinedSegments = totalVideoSegments + totalAudioSegments

    // ---- Step 3: Download video (and optional separate audio rendition) ----
    val videoBytes = downloadHlsMediaPlaylist(
        playlistUrl = variantUrl,
        playlist = videoPlaylist,
        headers = headers,
        checkpointKey = fileName,
        sink = sink,
        fetcher = fetcher,
        aesCipher = aesCipher,
        checkpointStore = checkpointStore,
        maxConcurrentSegments = maxConcurrentSegments,
        onProgress = { completed, _, bytes ->
            onProgress(completed, totalCombinedSegments, bytes)
        },
    )

    if (audioUrl != null && audioPlaylist != null && audioSink != null) {
        downloadHlsMediaPlaylist(
            playlistUrl = audioUrl,
            playlist = audioPlaylist,
            headers = headers,
            checkpointKey = "$fileName.audio",
            sink = audioSink,
            fetcher = fetcher,
            aesCipher = aesCipher,
            checkpointStore = checkpointStore,
            maxConcurrentSegments = maxConcurrentSegments,
            onProgress = { completed, _, bytes ->
                onProgress(totalVideoSegments + completed, totalCombinedSegments, videoBytes + bytes)
            },
        )
    }

    // Download complete — delete checkpoints.
    checkpointStore.delete(fileName)
    if (audioPlaylist != null) {
        checkpointStore.delete("$fileName.audio")
    }
}

private suspend fun downloadHlsMediaPlaylist(
    playlistUrl: String,
    playlist: HlsMediaPlaylist,
    headers: Map<String, String>,
    checkpointKey: String,
    sink: HlsOutputSink,
    fetcher: HlsSegmentFetcher,
    aesCipher: HlsAesCipher,
    checkpointStore: HlsCheckpointStore,
    maxConcurrentSegments: Int,
    onProgress: HlsProgressCallback,
): Long {
    val existingCheckpoint = checkpointStore.load(checkpointKey)
    val resumeFromSegment: Int
    if (existingCheckpoint != null && existingCheckpoint.variantUrl == playlistUrl) {
        resumeFromSegment = existingCheckpoint.lastFlushedIndex + 1
    } else {
        resumeFromSegment = 0
        if (sink.length() > 0L) {
            sink.open(append = false).use { it.flush() }
        }
    }

    val mediaSegments = playlist.segments.filter { !it.isInitSegment }
    val totalMediaSegments = mediaSegments.size
    val initSegment = playlist.segments.firstOrNull { it.isInitSegment }

    checkpointStore.save(
        checkpointKey,
        HlsCheckpoint(
            variantUrl = playlistUrl,
            totalSegments = totalMediaSegments,
            lastFlushedIndex = (resumeFromSegment - 1).coerceAtLeast(-1),
        ),
    )

    val keyCache = mutableMapOf<String, ByteArray>()

    suspend fun resolveKey(encKey: HlsEncryptionKey): ByteArray =
        keyCache.getOrPut(encKey.keyUri) {
            fetcher.fetch(encKey.keyUri, headers)
        }

    fun buildIv(encKey: HlsEncryptionKey, segmentIndex: Long): ByteArray {
        return encKey.iv ?: ByteArray(16).also { iv ->
            var n = segmentIndex
            for (j in 15 downTo 0) {
                iv[j] = (n and 0xFF).toByte()
                n = n shr 8
            }
        }
    }

    val semaphore = Semaphore(maxConcurrentSegments)
    val output = sink.open(append = resumeFromSegment > 0 || (initSegment != null && sink.length() > 0L))

    var completedCount = resumeFromSegment
    var downloadedBytes = sink.length()

    try {
        coroutineScope {
            if (initSegment != null && sink.length() == 0L) {
                ensureActive()
                val initBytes = semaphore.withPermit { fetcher.fetch(initSegment.uri, headers, initSegment.byteRange) }
                val decrypted = if (initSegment.encryptionKey != null) {
                    val key = resolveKey(initSegment.encryptionKey)
                    val iv = buildIv(initSegment.encryptionKey, 0L)
                    aesCipher.decrypt(initBytes, key, iv)
                } else initBytes
                output.write(decrypted)
                output.flush()
                downloadedBytes += decrypted.size
            }

            val pendingFetches = ArrayDeque<Pair<Int, Deferred<ByteArray>>>()
            var nextToSchedule = resumeFromSegment.coerceAtLeast(0)
            if (resumeFromSegment > 0) {
                completedCount = minOf(resumeFromSegment, totalMediaSegments)
            }

            fun enqueueNext() {
                while (nextToSchedule < totalMediaSegments && pendingFetches.size < maxConcurrentSegments) {
                    val idx = nextToSchedule++
                    val seg = mediaSegments[idx]
                    val deferred = async {
                        semaphore.withPermit {
                            ensureActive()
                            fetcher.fetch(seg.uri, headers, seg.byteRange)
                        }
                    }
                    pendingFetches.addLast(idx to deferred)
                }
            }

            enqueueNext()
            while (pendingFetches.isNotEmpty()) {
                ensureActive()
                val (absoluteIndex, deferred) = pendingFetches.removeFirst()
                val segment = mediaSegments[absoluteIndex]
                enqueueNext()

                val rawBytes = deferred.await()
                ensureActive()

                val decryptedBytes = if (segment.encryptionKey != null) {
                    val key = resolveKey(segment.encryptionKey)
                    val iv = buildIv(segment.encryptionKey, absoluteIndex.toLong())
                    aesCipher.decrypt(rawBytes, key, iv)
                } else rawBytes

                val segmentBytes = if (initSegment == null) {
                    stripLeadingGarbageBeforeTsSync(decryptedBytes)
                } else decryptedBytes

                output.write(segmentBytes)
                output.flush()
                downloadedBytes += segmentBytes.size
                completedCount = absoluteIndex + 1

                checkpointStore.save(
                    checkpointKey,
                    HlsCheckpoint(
                        variantUrl = playlistUrl,
                        totalSegments = totalMediaSegments,
                        lastFlushedIndex = absoluteIndex,
                    ),
                )

                onProgress(completedCount, totalMediaSegments, downloadedBytes)
            }
        }
    } catch (cancelled: CancellationException) {
        output.flush()
        output.close()
        throw cancelled
    }

    output.close()
    return downloadedBytes
}

/** Sanitizes [headers] removing hop-by-hop headers that must not be forwarded to segment URLs. */
internal fun sanitizeHlsRequestHeaders(headers: Map<String, String>): Map<String, String> {
    val blocked = setOf(
        "range", "if-range", "accept-encoding", "transfer-encoding",
        "connection", "keep-alive", "proxy-authorization", "te", "trailers", "upgrade",
    )
    return headers.filterKeys { it.lowercase() !in blocked }
}

private const val TS_PACKET_SIZE = 188
private const val TS_SYNC_BYTE: Byte = 0x47
private const val MAX_TS_SYNC_SCAN_BYTES = 2048

/**
 * Some HLS CDNs prepend a fake image header (e.g. a 1x1 PNG) or truncated packet before
 * the 188-byte-aligned MPEG-TS stream. Concatenating those prefixes breaks ExoPlayer's
 * TsExtractor. This finds the first 188-byte-aligned sync run and trims any leading
 * non-aligned prefix.
 */
internal fun stripLeadingGarbageBeforeTsSync(data: ByteArray): ByteArray {
    if (data.size < TS_PACKET_SIZE * 2) return data
    if (
        data[0] == TS_SYNC_BYTE &&
        data[TS_PACKET_SIZE] == TS_SYNC_BYTE &&
        data.size % TS_PACKET_SIZE == 0 &&
        (data.size < TS_PACKET_SIZE * 3 || data[TS_PACKET_SIZE * 2] == TS_SYNC_BYTE)
    ) {
        return data
    }

    val scanLimit = minOf(MAX_TS_SYNC_SCAN_BYTES, data.size - TS_PACKET_SIZE)
    var fallbackOffset: Int? = null
    for (candidate in 0 until scanLimit) {
        if (data[candidate] != TS_SYNC_BYTE) continue
        val availablePackets = (data.size - candidate) / TS_PACKET_SIZE
        val requiredSyncs = minOf(5, availablePackets)
        if (requiredSyncs < 2) break
        var allMatch = true
        for (p in 1 until requiredSyncs) {
            if (data[candidate + p * TS_PACKET_SIZE] != TS_SYNC_BYTE) {
                allMatch = false
                break
            }
        }
        if (!allMatch) continue
        if ((data.size - candidate) % TS_PACKET_SIZE == 0) {
            return if (candidate == 0) data else data.copyOfRange(candidate, data.size)
        }
        if (fallbackOffset == null) {
            fallbackOffset = candidate
        }
    }
    return if (fallbackOffset != null && fallbackOffset > 0) {
        data.copyOfRange(fallbackOffset, data.size)
    } else {
        data
    }
}
