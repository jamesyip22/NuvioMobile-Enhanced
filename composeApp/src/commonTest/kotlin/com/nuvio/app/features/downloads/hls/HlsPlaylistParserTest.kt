package com.nuvio.app.features.downloads.hls

import com.nuvio.app.features.downloads.DownloadPreferredResolution
import com.nuvio.app.features.downloads.isHlsDownloadUrl
import com.nuvio.app.features.downloads.isSupportedDownloadUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HlsPlaylistParserTest {

    // -------------------------------------------------------------------------
    // resolveUri
    // -------------------------------------------------------------------------

    @Test fun resolveUri_absolute_unchanged() {
        val uri = "https://cdn.example.com/seg0.ts"
        assertEquals(uri, HlsPlaylistParser.resolveUri(uri, "https://base.example.com/path/playlist.m3u8"))
    }

    @Test fun resolveUri_relative_resolved_against_base() {
        val result = HlsPlaylistParser.resolveUri("seg0.ts", "https://cdn.example.com/hls/playlist.m3u8")
        assertEquals("https://cdn.example.com/hls/seg0.ts", result)
    }

    @Test fun resolveUri_relative_deep_path() {
        val result = HlsPlaylistParser.resolveUri("../720p/playlist.m3u8", "https://cdn.example.com/hls/1080p/master.m3u8")
        // Simple prefix join — the parser does not collapse ".." but that's OK for HLS servers
        assertEquals("https://cdn.example.com/hls/1080p/../720p/playlist.m3u8", result)
    }

    // -------------------------------------------------------------------------
    // parseMaster — variant selection
    // -------------------------------------------------------------------------

    private val masterPlaylist = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720,CODECS="avc1.640028,mp4a.40.2"
        720p/playlist.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"
        1080p/playlist.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=3840x2160,CODECS="avc1.640028,mp4a.40.2"
        2160p/playlist.m3u8
    """.trimIndent()

    @Test fun parseMaster_selects_1080p_when_preferred() {
        val result = HlsPlaylistParser.parseMaster(masterPlaylist, "https://cdn.example.com/", DownloadPreferredResolution.P1080)
        assertTrue(result.variantUrl.contains("1080p"), "Expected 1080p, got: ${result.variantUrl}")
        assertNull(result.audioUrl)
    }

    @Test fun parseMaster_selects_720p_when_preferred() {
        val result = HlsPlaylistParser.parseMaster(masterPlaylist, "https://cdn.example.com/", DownloadPreferredResolution.P720)
        assertTrue(result.variantUrl.contains("720p"), "Expected 720p, got: ${result.variantUrl}")
    }

    @Test fun parseMaster_selects_2160p_when_preferred() {
        val result = HlsPlaylistParser.parseMaster(masterPlaylist, "https://cdn.example.com/", DownloadPreferredResolution.P2160)
        assertTrue(result.variantUrl.contains("2160p"), "Expected 2160p, got: ${result.variantUrl}")
    }

    @Test fun parseMaster_falls_back_to_highest_bandwidth_when_all_exceed_cap() {
        val tinyPlaylist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=3840x2160
            2160p/playlist.m3u8
        """.trimIndent()
        val result = HlsPlaylistParser.parseMaster(tinyPlaylist, "https://cdn.example.com/", DownloadPreferredResolution.P720)
        assertTrue(result.variantUrl.contains("2160p"))
    }

    @Test fun parseMaster_selects_highest_bandwidth_within_cap_when_multiple_match() {
        // Both 720p variants are ≤ 1080p; should pick higher bandwidth
        val playlist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=1280x720
            720p_low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            720p_high.m3u8
        """.trimIndent()
        val result = HlsPlaylistParser.parseMaster(playlist, "https://cdn.example.com/", DownloadPreferredResolution.P1080)
        assertTrue(result.variantUrl.contains("720p_high"))
    }

    @Test fun parseMaster_no_resolution_attribute_treated_as_matching() {
        val playlist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=5000000
            stream.m3u8
        """.trimIndent()
        val result = HlsPlaylistParser.parseMaster(playlist, "https://cdn.example.com/", DownloadPreferredResolution.P720)
        assertTrue(result.variantUrl.contains("stream.m3u8"))
    }

    @Test fun parseMaster_resolves_audio_group() {
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",URI="audio_en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,AUDIO="audio"
            video.m3u8
        """.trimIndent()
        val result = HlsPlaylistParser.parseMaster(playlist, "https://cdn.example.com/", DownloadPreferredResolution.P1080)
        assertNotNull(result.audioUrl)
        assertTrue(result.audioUrl!!.contains("audio_en.m3u8"))
    }

    @Test fun parseMaster_prefers_default_audio_rendition() {
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Spanish",URI="audio_es.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=YES,URI="audio_en.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="French",URI="audio_fr.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,AUDIO="audio"
            video.m3u8
        """.trimIndent()
        val result = HlsPlaylistParser.parseMaster(playlist, "https://cdn.example.com/", DownloadPreferredResolution.P1080)
        assertNotNull(result.audioUrl)
        assertTrue(result.audioUrl!!.contains("audio_en.m3u8"))
    }

    @Test fun parseMaster_throws_on_no_variants() {
        assertFailsWith<HlsParseException> {
            HlsPlaylistParser.parseMaster("#EXTM3U\n# just a comment\n", "https://cdn.example.com/", DownloadPreferredResolution.P1080)
        }
    }

    // -------------------------------------------------------------------------
    // parseMedia — basic
    // -------------------------------------------------------------------------

    private val simpleMediaPlaylist = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:10
        #EXTINF:9.009,
        segment0.ts
        #EXTINF:9.009,
        segment1.ts
        #EXTINF:3.003,
        segment2.ts
        #EXT-X-ENDLIST
    """.trimIndent()

    @Test fun parseMedia_basic_segment_count_and_uris() {
        val playlist = HlsPlaylistParser.parseMedia(simpleMediaPlaylist, "https://cdn.example.com/hls/")
        // No init segment; all 3 are media segments
        assertEquals(3, playlist.segments.size)
        assertTrue(playlist.segments.none { it.isInitSegment })
        assertTrue(playlist.segments[0].uri.endsWith("segment0.ts"))
        assertTrue(playlist.segments[2].uri.endsWith("segment2.ts"))
    }

    @Test fun parseMedia_total_duration() {
        val playlist = HlsPlaylistParser.parseMedia(simpleMediaPlaylist, "https://cdn.example.com/hls/")
        assertTrue(playlist.totalDurationSeconds > 21.0 && playlist.totalDurationSeconds < 22.0)
    }

    @Test fun parseMedia_rejects_live_playlist_missing_endlist() {
        val live = "#EXTM3U\n#EXTINF:9.0,\nseg0.ts\n"
        assertFailsWith<HlsParseException> {
            HlsPlaylistParser.parseMedia(live, "https://cdn.example.com/")
        }
    }

    @Test fun parseMedia_rejects_empty_segments() {
        val empty = "#EXTM3U\n#EXT-X-ENDLIST\n"
        assertFailsWith<HlsParseException> {
            HlsPlaylistParser.parseMedia(empty, "https://cdn.example.com/")
        }
    }

    // -------------------------------------------------------------------------
    // parseMedia — relative URIs
    // -------------------------------------------------------------------------

    @Test fun parseMedia_resolves_relative_segment_uris() {
        val playlist = HlsPlaylistParser.parseMedia(simpleMediaPlaylist, "https://cdn.example.com/hls/720p.m3u8")
        assertTrue(playlist.segments[0].uri.startsWith("https://cdn.example.com/hls/"))
    }

    // -------------------------------------------------------------------------
    // parseMedia — EXT-X-BYTERANGE
    // -------------------------------------------------------------------------

    @Test fun parseMedia_byterange_explicit_offset() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:1234@0
            media.ts
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:5678@1234
            media.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlist = HlsPlaylistParser.parseMedia(content, "https://cdn.example.com/")
        assertEquals(0L until 1234L, playlist.segments[0].byteRange)
        assertEquals(1234L until (1234L + 5678L), playlist.segments[1].byteRange)
    }

    @Test fun parseMedia_byterange_continuation() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:1000@0
            media.ts
            #EXTINF:9.0,
            #EXT-X-BYTERANGE:2000
            media.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlist = HlsPlaylistParser.parseMedia(content, "https://cdn.example.com/")
        assertEquals(1000L until 3000L, playlist.segments[1].byteRange)
    }

    // -------------------------------------------------------------------------
    // parseMedia — EXT-X-KEY (AES-128)
    // -------------------------------------------------------------------------

    @Test fun parseMedia_aes128_key_parsed() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.example.com/key",IV=0x00000000000000000000000000000001
            #EXTINF:9.0,
            seg0.ts
            #EXTINF:9.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlist = HlsPlaylistParser.parseMedia(content, "https://cdn.example.com/")
        playlist.segments.forEach { seg ->
            assertNotNull(seg.encryptionKey)
            assertEquals("https://keys.example.com/key", seg.encryptionKey!!.keyUri)
            assertNotNull(seg.encryptionKey!!.iv)
        }
    }

    @Test fun parseMedia_key_method_none_clears_key() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.example.com/key"
            #EXTINF:9.0,
            seg0.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:9.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlist = HlsPlaylistParser.parseMedia(content, "https://cdn.example.com/")
        assertNotNull(playlist.segments[0].encryptionKey)
        assertNull(playlist.segments[1].encryptionKey)
    }

    @Test fun parseMedia_unsupported_encryption_throws() {
        val content = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="https://keys.example.com/key"
            #EXTINF:9.0,
            seg0.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        assertFailsWith<HlsParseException> {
            HlsPlaylistParser.parseMedia(content, "https://cdn.example.com/")
        }
    }

    // -------------------------------------------------------------------------
    // parseMedia — EXT-X-MAP (fMP4 init segment)
    // -------------------------------------------------------------------------

    @Test fun parseMedia_init_segment_prepended() {
        val content = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-TARGETDURATION:10
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:9.0,
            seg0.m4s
            #EXTINF:9.0,
            seg1.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val playlist = HlsPlaylistParser.parseMedia(content, "https://cdn.example.com/")
        assertEquals(3, playlist.segments.size, "Expected init + 2 media segments")
        assertTrue(playlist.segments[0].isInitSegment)
        assertTrue(playlist.segments[0].uri.endsWith("init.mp4"))
        assertTrue(!playlist.segments[1].isInitSegment)
    }

    // -------------------------------------------------------------------------
    // isSupportedDownloadUrl / isHlsDownloadUrl (from DownloadsRepository)
    // -------------------------------------------------------------------------

    @Test fun hlsUrl_accepted_by_isSupportedDownloadUrl() {
        assertTrue("https://cdn.example.com/stream.m3u8".isSupportedDownloadUrl())
        assertTrue("https://cdn.example.com/stream.m3u8?token=abc".isSupportedDownloadUrl())
        assertTrue("http://cdn.example.com/stream.m3u8".isSupportedDownloadUrl())
    }

    @Test fun hlsUrl_detected_by_isHlsDownloadUrl() {
        assertTrue("https://cdn.example.com/stream.m3u8".isHlsDownloadUrl())
        assertTrue("https://cdn.example.com/stream.m3u8?token=abc&x=1".isHlsDownloadUrl())
    }

    @Test fun non_hls_url_not_hls() {
        assertTrue(!"https://cdn.example.com/movie.mp4".isHlsDownloadUrl())
        assertTrue(!"https://cdn.example.com/movie.mkv".isHlsDownloadUrl())
    }

    @Test fun magnet_rejected() {
        assertTrue(!"magnet:?xt=urn:btih:abc".isSupportedDownloadUrl())
    }

    @Test fun dash_rejected() {
        assertTrue(!"https://cdn.example.com/stream.mpd".isSupportedDownloadUrl())
    }
}
