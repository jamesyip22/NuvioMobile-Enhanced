package com.nuvio.app.features.downloads.hls

import kotlinx.serialization.Serializable

/**
 * Represents a parsed HLS segment, with optional byte-range and AES-128 key info.
 */
internal data class HlsSegment(
    val uri: String,
    val durationSeconds: Double,
    val byteRange: LongRange? = null,     // null = full resource
    val encryptionKey: HlsEncryptionKey? = null,
    val isInitSegment: Boolean = false,   // true for #EXT-X-MAP entries
)

/** AES-128-CBC key descriptor from #EXT-X-KEY. */
internal data class HlsEncryptionKey(
    val keyUri: String,
    val iv: ByteArray?,                   // null → use segment sequence number as IV
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HlsEncryptionKey) return false
        return keyUri == other.keyUri && iv.contentEquals(other.iv ?: ByteArray(0))
    }
    override fun hashCode(): Int = 31 * keyUri.hashCode() + (iv?.contentHashCode() ?: 0)
    private fun ByteArray?.contentEquals(other: ByteArray): Boolean {
        if (this == null) return other.isEmpty()
        return this.contentEquals(other)
    }
}

/**
 * Result of parsing a master playlist: selected video variant URL and optional separate audio URL.
 */
internal data class HlsMasterResult(
    val variantUrl: String,
    val audioUrl: String? = null,         // separate audio rendition, if any
)

/** Fully parsed media playlist ready for download. */
internal data class HlsMediaPlaylist(
    val baseUrl: String,
    val segments: List<HlsSegment>,       // includes the init segment at index 0, if present
    val totalDurationSeconds: Double,
)

/** Lightweight checkpoint written alongside a `.part` file for pause/resume. */
@Serializable
internal data class HlsCheckpoint(
    val variantUrl: String,
    val totalSegments: Int,
    val lastFlushedIndex: Int,            // index of last segment fully written to .part
)
