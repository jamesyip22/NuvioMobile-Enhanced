package com.nuvio.app.features.downloads.hls

/**
 * Resolves and cleans up the optional sidecar audio file produced when an HLS master playlist
 * serves a separate `#EXT-X-MEDIA:TYPE=AUDIO` rendition.
 */
internal expect object HlsSidecarAudioStorage {
    /** Returns the playable `file://` URI for the sidecar audio of [localVideoUri], or `null` if none exists. */
    fun localAudioUri(localVideoUri: String?): String?

    /** Removes any sidecar audio file associated with [localVideoUri]. */
    fun remove(localVideoUri: String?)
}
