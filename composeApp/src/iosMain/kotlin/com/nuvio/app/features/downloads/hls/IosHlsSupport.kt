package com.nuvio.app.features.downloads.hls

import com.nuvio.app.features.plugins.cryptointerop.CCCrypt
import com.nuvio.app.features.plugins.cryptointerop.kCCAlgorithmAES128
import com.nuvio.app.features.plugins.cryptointerop.kCCDecrypt
import com.nuvio.app.features.plugins.cryptointerop.kCCOptionPKCS7Padding
import com.nuvio.app.features.plugins.cryptointerop.kCCSuccess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.ULongVar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.setValue
import platform.Foundation.writeToFile
import platform.Foundation.valueForHTTPHeaderField
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fwrite
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

// ---- HTTP Fetcher ----------------------------------------------------------------

internal class IosHlsSegmentFetcher(
    private val sanitizedHeaders: Map<String, String>,
) : HlsSegmentFetcher {

    @OptIn(ExperimentalForeignApi::class)
    override suspend fun fetch(
        url: String,
        headers: Map<String, String>,
        byteRange: LongRange?,
    ): ByteArray = suspendCancellableCoroutine { cont ->
        val nsUrl = NSURL.URLWithString(url)
            ?: run { cont.resumeWithException(Exception("Invalid URL: $url")); return@suspendCancellableCoroutine }
        val request = NSMutableURLRequest(nsUrl).apply {
            cachePolicy = NSURLRequestReloadIgnoringLocalCacheData
            sanitizedHeaders.forEach { (k, v) -> setValue(v, forHTTPHeaderField = k) }
            byteRange?.let { setValue("bytes=${it.first}-${it.last}", forHTTPHeaderField = "Range") }
        }
        val session = NSURLSession.sharedSession
        val task = session.dataTaskWithRequest(request) { data, response, error ->
            when {
                error != null -> cont.resumeWithException(Exception(error.localizedDescription))
                data == null -> cont.resumeWithException(Exception("Empty response body for $url"))
                else -> {
                    val httpResp = response as? NSHTTPURLResponse
                    val code = httpResp?.statusCode?.toInt() ?: 200
                    if (code !in 200..299) {
                        cont.resumeWithException(Exception("HTTP $code for $url"))
                        return@dataTaskWithRequest
                    }
                    val bytes = data.toByteArray()
                    cont.resume(bytes)
                }
            }
        }
        cont.invokeOnCancellation { task.cancel() }
        task.resume()
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun NSData.toByteArray(): ByteArray {
        val result = ByteArray(length.toInt())
        result.usePinned { pinned ->
            platform.posix.memcpy(pinned.addressOf(0), bytes, length)
        }
        return result
    }
}

// ---- AES-128-CBC Cipher ----------------------------------------------------------

@OptIn(ExperimentalForeignApi::class)
internal object IosHlsAesCipher : HlsAesCipher {
    override fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        // Output can be up to input size + 16 bytes for PKCS7 block
        val output = ByteArray(data.size + 16)
        memScoped {
            val moved = alloc<ULongVar>()
            val status = data.usePinned { dataPin ->
                key.usePinned { keyPin ->
                    iv.usePinned { ivPin ->
                        output.usePinned { outPin ->
                            CCCrypt(
                                op = kCCDecrypt,
                                alg = kCCAlgorithmAES128,
                                options = kCCOptionPKCS7Padding,
                                key = keyPin.addressOf(0),
                                keyLength = key.size.convert(),
                                iv = ivPin.addressOf(0),
                                dataIn = dataPin.addressOf(0),
                                dataInLength = data.size.convert(),
                                dataOut = outPin.addressOf(0),
                                dataOutAvailable = output.size.convert(),
                                dataOutMoved = moved.ptr,
                            )
                        }
                    }
                }
            }
            if (status != kCCSuccess) {
                throw Exception("AES-128-CBC decryption failed: status=$status")
            }
            return output.copyOf(moved.value.toInt())
        }
    }
}

// ---- Checkpoint Store ------------------------------------------------------------

internal class IosHlsCheckpointStore(private val downloadsDirectory: String) : HlsCheckpointStore {
    private val json = Json { ignoreUnknownKeys = true }

    private fun checkpointPath(fileName: String) = "$downloadsDirectory/$fileName.hls.json"

    @OptIn(ExperimentalForeignApi::class)
    override fun load(fileName: String): HlsCheckpoint? = try {
        val path = checkpointPath(fileName)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return null
        val text = NSString.stringWithContentsOfFile(path, encoding = platform.Foundation.NSUTF8StringEncoding, error = null) as? String
            ?: return null
        json.decodeFromString<HlsCheckpoint>(text)
    } catch (_: Exception) { null }

    @OptIn(ExperimentalForeignApi::class)
    override fun save(fileName: String, checkpoint: HlsCheckpoint) {
        try {
            val text = json.encodeToString(checkpoint)
            (text as NSString).writeToFile(checkpointPath(fileName), atomically = true, encoding = platform.Foundation.NSUTF8StringEncoding, error = null)
        } catch (_: Exception) {}
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun delete(fileName: String) {
        try { NSFileManager.defaultManager.removeItemAtPath(checkpointPath(fileName), error = null) } catch (_: Exception) {}
    }
}

// ---- HlsOutputSink implementation using posix FILE* ------------------------------

@OptIn(ExperimentalForeignApi::class)
internal class IosHlsOutputSink(private val path: String) : HlsOutputSink {

    override fun length(): Long {
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return 0L
        return try {
            val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null) ?: return 0L
            (attrs["NSFileSize"] as? Long) ?: 0L
        } catch (_: Exception) { 0L }
    }

    override fun open(append: Boolean): HlsOutputStream {
        val mode = if (append) "ab" else "wb"
        val fp: CPointer<FILE> = fopen(path, mode)
            ?: throw Exception("Cannot open HLS part file: $path")
        return object : HlsOutputStream {
            override fun write(data: ByteArray) {
                data.usePinned { pin ->
                    val written = fwrite(pin.addressOf(0), 1u, data.size.convert(), fp)
                    if (written.toLong() != data.size.toLong()) {
                        throw Exception("HLS part write failed (wrote $written of ${data.size})")
                    }
                }
            }
            override fun flush() { fflush(fp) }
            override fun close() { fclose(fp) }
        }
    }

    override fun close() = Unit
}
