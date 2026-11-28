package com.nuvio.app.features.downloads.hls

import android.util.Log
import com.nuvio.app.features.downloads.DownloadHttpException
import com.nuvio.app.features.downloads.FileDownloadSink
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

private const val TAG = "NuvioHlsDownload"

// ---- HTTP Fetcher ----------------------------------------------------------------

internal class AndroidHlsSegmentFetcher(
    private val client: OkHttpClient,
    private val sanitizedHeaders: Map<String, String>,
) : HlsSegmentFetcher {

    override suspend fun fetch(
        url: String,
        headers: Map<String, String>,
        byteRange: LongRange?,
    ): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).apply {
            sanitizedHeaders.forEach { (k, v) -> header(k, v) }
            byteRange?.let { header("Range", "bytes=${it.first}-${it.last}") }
        }.build()

        val call = client.newCall(request)
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw DownloadHttpException(response.code)
            }
            response.body?.bytes() ?: throw java.io.IOException("Empty response body for $url")
        }
    }
}

// ---- AES-128-CBC Cipher ----------------------------------------------------------

internal object AndroidHlsAesCipher : HlsAesCipher {
    override fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }
}

// ---- Checkpoint Store ------------------------------------------------------------

internal class AndroidHlsCheckpointStore(private val directory: File) : HlsCheckpointStore {
    private val json = Json { ignoreUnknownKeys = true }

    private fun checkpointFile(fileName: String) = File(directory, "$fileName.hls.json")

    override fun load(fileName: String): HlsCheckpoint? = try {
        val file = checkpointFile(fileName)
        if (!file.isFile) return null
        json.decodeFromString<HlsCheckpoint>(file.readText())
    } catch (e: Exception) {
        Log.w(TAG, "Could not read HLS checkpoint for $fileName", e)
        null
    }

    override fun save(fileName: String, checkpoint: HlsCheckpoint) {
        try {
            checkpointFile(fileName).writeText(json.encodeToString(checkpoint))
        } catch (e: Exception) {
            Log.w(TAG, "Could not save HLS checkpoint for $fileName", e)
        }
    }

    override fun delete(fileName: String) {
        checkpointFile(fileName).delete()
    }
}

// ---- HlsOutputSink adapter over FileDownloadSink ---------------------------------

internal class AndroidHlsOutputSink(private val file: File) : HlsOutputSink {
    private val delegate = FileDownloadSink(file)

    override fun length(): Long = delegate.length()

    override fun open(append: Boolean): HlsOutputStream {
        val fos = delegate.open(append)
        return object : HlsOutputStream {
            override fun write(data: ByteArray) = fos.write(data)
            override fun flush() = fos.fd.sync()
            override fun close() = fos.close()
        }
    }

    override fun close() = Unit
}
