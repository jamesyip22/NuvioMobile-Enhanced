package com.nuvio.app.features.downloads.hls

import com.nuvio.app.features.downloads.AndroidDownloadExport
import java.io.File
import java.net.URI

internal actual object HlsSidecarAudioStorage {
    fun privateAudioFile(privateVideo: File): File = File(privateVideo.path + ".audio.ts")

    actual fun localAudioUri(localVideoUri: String?): String? {
        if (localVideoUri.isNullOrBlank()) return null
        val file = resolveAudioFile(localVideoUri) ?: return null
        return file.takeIf { it.isFile && it.length() > 0L }?.toURI()?.toString()
    }

    actual fun remove(localVideoUri: String?) {
        if (localVideoUri.isNullOrBlank()) return
        runCatching { resolveAudioFile(localVideoUri)?.delete() }
    }

    private fun resolveAudioFile(localVideoUri: String): File? = runCatching {
        if (AndroidDownloadExport.isContentUri(localVideoUri)) {
            AndroidDownloadExport.hlsAudioFile(localVideoUri)
        } else {
            val path = if (localVideoUri.startsWith("file:", ignoreCase = true)) {
                File(URI(localVideoUri)).path
            } else {
                localVideoUri
            }
            File(path + ".audio.ts")
        }
    }.getOrNull()
}
