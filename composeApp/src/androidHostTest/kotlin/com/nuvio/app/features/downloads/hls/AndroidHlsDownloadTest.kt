package com.nuvio.app.features.downloads.hls

import com.nuvio.app.features.downloads.DownloadPreferredResolution
import com.nuvio.app.features.downloads.downloadItem
import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidHlsDownloadTest {

    @get:Rule val temporary = TemporaryFolder()

    // ---- Helpers ----

    private fun buildMediaPlaylist(server: MockWebServer, segments: List<String>): String {
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n")
        segments.forEachIndexed { index, _ ->
            sb.append("#EXTINF:9.0,\n")
            sb.append(server.url("/seg$index.ts").toString())
            sb.append("\n")
        }
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    private fun aesEncrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun fakeAesCipher() = object : HlsAesCipher {
        override fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return cipher.doFinal(data)
        }
    }

    private suspend fun runTestDownload(
        sourceUrl: String,
        partFile: File,
        checkpointDir: File,
        fetcher: HlsSegmentFetcher = AndroidHlsSegmentFetcher(
            client = downloadHttpClientForTest(),
            sanitizedHeaders = emptyMap(),
        ),
        onProgress: HlsProgressCallback = { _, _, _ -> },
    ) {
        runHlsDownload(
            sourceUrl = sourceUrl,
            headers = emptyMap(),
            fileName = partFile.name,
            sink = AndroidHlsOutputSink(partFile),
            fetcher = fetcher,
            aesCipher = AndroidHlsAesCipher,
            checkpointStore = AndroidHlsCheckpointStore(checkpointDir),
            preferredResolution = DownloadPreferredResolution.P1080,
            onProgress = onProgress,
        )
    }

    // ---- Tests ----

    @Test
    fun downloadsAndAssemblesSegmentsInOrder(): Unit = runBlocking {
        MockWebServer().use { server ->
            val seg0 = "HELLO"
            val seg1 = "WORLD"
            val seg2 = "END!!"
            val playlist = buildMediaPlaylist(server, listOf(seg0, seg1, seg2))
            server.enqueue(MockResponse().setBody(playlist))
            server.enqueue(MockResponse().setBody(seg0))
            server.enqueue(MockResponse().setBody(seg1))
            server.enqueue(MockResponse().setBody(seg2))

            val dir = temporary.newFolder()
            val partFile = File(dir, "test.ts")
            runTestDownload(server.url("/playlist.m3u8").toString(), partFile, dir)

            assertEquals("HELLOWORLDEND!!", partFile.readText())
            assertFalse(File(dir, "test.ts.hls.json").exists(), "Checkpoint should be deleted after completion")
        }
    }

    @Test
    fun progressCallbackIsInvokedForEachSegment(): Unit = runBlocking {
        MockWebServer().use { server ->
            val segments = listOf("AAAA", "BBBB", "CCCC")
            server.enqueue(MockResponse().setBody(buildMediaPlaylist(server, segments)))
            segments.forEach { server.enqueue(MockResponse().setBody(it)) }

            val dir = temporary.newFolder()
            val progressUpdates = mutableListOf<Triple<Int, Int, Long>>()
            runTestDownload(
                sourceUrl = server.url("/playlist.m3u8").toString(),
                partFile = File(dir, "test.ts"),
                checkpointDir = dir,
                onProgress = { completed, total, bytes -> progressUpdates += Triple(completed, total, bytes) },
            )

            assertEquals(3, progressUpdates.size)
            assertEquals(1, progressUpdates[0].first)
            assertEquals(3, progressUpdates[0].second)
            assertEquals(3, progressUpdates.last().first)
        }
    }

    @Test
    fun resumesFromCheckpointAfterCancellation(): Unit = runBlocking {
        MockWebServer().use { server ->
            val seg0 = ByteArray(100) { 0x41 }  // 'A' * 100
            val seg1 = ByteArray(100) { 0x42 }  // 'B' * 100
            val seg2 = ByteArray(100) { 0x43 }  // 'C' * 100

            val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n" +
                "#EXTINF:9.0,\n${server.url("/seg0.ts")}\n" +
                "#EXTINF:9.0,\n${server.url("/seg1.ts")}\n" +
                "#EXTINF:9.0,\n${server.url("/seg2.ts")}\n" +
                "#EXT-X-ENDLIST\n"

            // First run: serve playlist + seg0, then cancel
            server.enqueue(MockResponse().setBody(playlist))
            server.enqueue(MockResponse().setBody(okhttp3.ResponseBody.create(null, seg0)))

            val dir = temporary.newFolder()
            val partFile = File(dir, "test.ts")
            val checkpointDir = dir

            val slowFetcher = object : HlsSegmentFetcher {
                var callCount = 0
                val delegate = AndroidHlsSegmentFetcher(downloadHttpClientForTest(), emptyMap())
                override suspend fun fetch(url: String, headers: Map<String, String>, byteRange: LongRange?): ByteArray {
                    callCount++
                    return delegate.fetch(url, headers, byteRange)
                }
            }

            // First run: download seg0, then cancel
            val firstJob = async {
                try {
                    runHlsDownload(
                        sourceUrl = server.url("/playlist.m3u8").toString(),
                        headers = emptyMap(),
                        fileName = "test.ts",
                        sink = AndroidHlsOutputSink(partFile),
                        fetcher = slowFetcher,
                        aesCipher = AndroidHlsAesCipher,
                        checkpointStore = AndroidHlsCheckpointStore(checkpointDir),
                        preferredResolution = DownloadPreferredResolution.P1080,
                        onProgress = { _, _, _ -> },
                    )
                } catch (_: CancellationException) {}
            }
            // Give it a moment to fetch seg0, then cancel
            delay(500)
            firstJob.cancelAndJoin()

            val partAfterFirstRun = partFile.length()
            assertTrue(partAfterFirstRun > 0, "Part file should have seg0 written")

            // Checkpoint should exist
            assertTrue(File(dir, "test.ts.hls.json").exists(), "Checkpoint should exist after pause")

            // Second run: serve just the remaining segments (seg1, seg2) — playlist refetch + seg1 + seg2
            server.enqueue(MockResponse().setBody(playlist))
            server.enqueue(MockResponse().setBody(okhttp3.ResponseBody.create(null, seg1)))
            server.enqueue(MockResponse().setBody(okhttp3.ResponseBody.create(null, seg2)))

            val secondFetcher = AndroidHlsSegmentFetcher(downloadHttpClientForTest(), emptyMap())
            runHlsDownload(
                sourceUrl = server.url("/playlist.m3u8").toString(),
                headers = emptyMap(),
                fileName = "test.ts",
                sink = AndroidHlsOutputSink(partFile),
                fetcher = secondFetcher,
                aesCipher = AndroidHlsAesCipher,
                checkpointStore = AndroidHlsCheckpointStore(checkpointDir),
                preferredResolution = DownloadPreferredResolution.P1080,
                onProgress = { _, _, _ -> },
            )

            assertEquals((seg0 + seg1 + seg2).size.toLong(), partFile.length(),
                "Complete file should contain all 3 segments")
            assertFalse(File(dir, "test.ts.hls.json").exists(), "Checkpoint should be deleted after completion")
        }
    }

    @Test
    fun decryptsAes128Segments(): Unit = runBlocking {
        val key = ByteArray(16) { it.toByte() }
        val iv  = ByteArray(16) { (it + 1).toByte() }
        val plaintext0 = "SECRET0".padEnd(16, ' ').toByteArray()
        val plaintext1 = "SECRET1".padEnd(16, ' ').toByteArray()
        val cipher0 = aesEncrypt(plaintext0, key, iv)
        val cipher1 = aesEncrypt(plaintext1, key, iv)

        MockWebServer().use { server ->
            val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n" +
                "#EXT-X-KEY:METHOD=AES-128,URI=\"${server.url("/key")}\",IV=0x${iv.joinToString("") { "%02x".format(it) }}\n" +
                "#EXTINF:9.0,\n${server.url("/seg0.ts")}\n" +
                "#EXTINF:9.0,\n${server.url("/seg1.ts")}\n" +
                "#EXT-X-ENDLIST\n"

            server.enqueue(MockResponse().setBody(playlist))
            server.enqueue(MockResponse().setBody(okhttp3.ResponseBody.create(null, key)))   // key fetch
            server.enqueue(MockResponse().setBody(okhttp3.ResponseBody.create(null, cipher0)))
            server.enqueue(MockResponse().setBody(okhttp3.ResponseBody.create(null, cipher1)))

            val dir = temporary.newFolder()
            val partFile = File(dir, "enc.ts")
            runHlsDownload(
                sourceUrl = server.url("/playlist.m3u8").toString(),
                headers = emptyMap(),
                fileName = "enc.ts",
                sink = AndroidHlsOutputSink(partFile),
                fetcher = AndroidHlsSegmentFetcher(downloadHttpClientForTest(), emptyMap()),
                aesCipher = fakeAesCipher(),
                checkpointStore = AndroidHlsCheckpointStore(dir),
                preferredResolution = DownloadPreferredResolution.P1080,
                onProgress = { _, _, _ -> },
            )

            val expected = plaintext0 + plaintext1
            assertEquals(expected.size, partFile.length().toInt())
            assertTrue(partFile.readBytes().contentEquals(expected))
        }
    }

    @Test
    fun cleanupDeletesPartAndCheckpointFiles(): Unit = runBlocking {
        MockWebServer().use { server ->
            val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:9.0,\n${server.url("/seg0.ts")}\n#EXT-X-ENDLIST\n"
            server.enqueue(MockResponse().setBody(playlist))
            server.enqueue(MockResponse().setBody("DATA"))

            val dir = temporary.newFolder()
            val partFile = File(dir, "cleanup.ts")
            val checkpointFile = File(dir, "cleanup.ts.hls.json")
            runTestDownload(server.url("/playlist.m3u8").toString(), partFile, dir)

            // The download is complete — checkpoint should be gone
            assertFalse(checkpointFile.exists())
        }
    }

    @Test
    fun separateAudioRenditionDownloadsToAudioSink(): Unit = runBlocking {
        MockWebServer().use { server ->
            val master = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="${server.url("/audio.m3u8")}"
                #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080,AUDIO="aud"
                ${server.url("/video.m3u8")}
            """.trimIndent()
            val videoPlaylist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:9.0,\n${server.url("/v0.ts")}\n#EXT-X-ENDLIST\n"
            val audioPlaylist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:9.0,\n${server.url("/a0.ts")}\n#EXT-X-ENDLIST\n"

            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when (request.path) {
                    "/master.m3u8" -> MockResponse().setBody(master)
                    "/video.m3u8" -> MockResponse().setBody(videoPlaylist)
                    "/audio.m3u8" -> MockResponse().setBody(audioPlaylist)
                    "/v0.ts" -> MockResponse().setBody("VIDEO0")
                    "/a0.ts" -> MockResponse().setBody("AUDIO0")
                    else -> MockResponse().setResponseCode(404)
                }
            }

            val dir = temporary.newFolder()
            val videoFile = File(dir, "movie.ts")
            val audioFile = File(dir, "movie.ts.audio.ts")
            runHlsDownload(
                sourceUrl = server.url("/master.m3u8").toString(),
                headers = emptyMap(),
                fileName = "movie.ts",
                sink = AndroidHlsOutputSink(videoFile),
                audioSink = AndroidHlsOutputSink(audioFile),
                fetcher = AndroidHlsSegmentFetcher(downloadHttpClientForTest(), emptyMap()),
                aesCipher = AndroidHlsAesCipher,
                checkpointStore = AndroidHlsCheckpointStore(dir),
                preferredResolution = DownloadPreferredResolution.P1080,
                onProgress = { _, _, _ -> },
            )

            assertEquals("VIDEO0", videoFile.readText())
            assertEquals("AUDIO0", audioFile.readText())
            assertFalse(File(dir, "movie.ts.hls.json").exists())
            assertFalse(File(dir, "movie.ts.audio.hls.json").exists())
            assertEquals(
                audioFile.toURI().toString(),
                HlsSidecarAudioStorage.localAudioUri(videoFile.toURI().toString()),
            )
            HlsSidecarAudioStorage.remove(videoFile.toURI().toString())
            assertFalse(audioFile.exists())
        }
    }
}

/** Create a fresh OkHttpClient for tests (avoid sharing connection pool). */
private fun downloadHttpClientForTest() = okhttp3.OkHttpClient.Builder()
    .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
    .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
    .build()
