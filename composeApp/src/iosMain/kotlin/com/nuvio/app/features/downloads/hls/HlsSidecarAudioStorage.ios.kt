package com.nuvio.app.features.downloads.hls

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL

@OptIn(ExperimentalForeignApi::class)
internal actual object HlsSidecarAudioStorage {
    fun privateAudioPath(videoPath: String): String = "$videoPath.audio.ts"

    actual fun localAudioUri(localVideoUri: String?): String? {
        if (localVideoUri.isNullOrBlank()) return null
        val audioPath = resolveAudioPath(localVideoUri) ?: return null
        if (!NSFileManager.defaultManager.fileExistsAtPath(audioPath)) return null
        val size = NSFileManager.defaultManager.attributesOfItemAtPath(audioPath, error = null)
            ?.get("NSFileSize") as? Long ?: 0L
        if (size <= 0L) return null
        return NSURL.fileURLWithPath(audioPath).absoluteString ?: "file://$audioPath"
    }

    actual fun remove(localVideoUri: String?) {
        if (localVideoUri.isNullOrBlank()) return
        val audioPath = resolveAudioPath(localVideoUri) ?: return
        NSFileManager.defaultManager.removeItemAtPath(audioPath, error = null)
    }

    private fun resolveAudioPath(localVideoUri: String): String? {
        val videoPath = NSURL(string = localVideoUri).path
            ?: localVideoUri.takeIf { it.startsWith("/") }
            ?: return null
        return privateAudioPath(videoPath)
    }
}
