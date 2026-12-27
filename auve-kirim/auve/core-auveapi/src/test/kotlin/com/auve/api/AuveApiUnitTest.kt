package com.auve.api

import com.auve.core.common.AppError
import com.auve.core.common.AppResult
import com.auve.core.model.AudioStreamInfo
import com.auve.core.model.LiveStreamStatus
import com.auve.core.model.MediaSourcePlatform
import com.auve.core.model.PlaybackIntegrationType
import com.auve.core.model.RegionClassification
import com.auve.core.model.Track
import com.auve.core.provider.LyricsLine
import com.auve.core.provider.LyricsProvider
import com.auve.core.provider.TrackLyrics
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuveApiUnitTest {

    @Test
    fun mapper_stripsPrefixesAndBuildsUrls() {
        assertEquals("dQw4w9WgXcQ", AuveApiMapper.stripTrackPrefix("auve|dQw4w9WgXcQ"))
        assertEquals("UC12345", AuveApiMapper.stripArtistPrefix("auve_art|UC12345"))
        assertEquals("MPREb_abc", AuveApiMapper.stripAlbumPrefix("auve_alb|MPREb_abc"))
        assertEquals("PLxyz", AuveApiMapper.stripPlaylistPrefix("auve_pl|PLxyz"))
        assertEquals("abc123", AuveApiMapper.stripVideoPrefix("auve_vid|abc123"))
        assertEquals("live123", AuveApiMapper.stripVideoPrefix("auve_live|live123"))
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", AuveApiMapper.buildMusicWatchUrl("auve|dQw4w9WgXcQ"))
        assertEquals("https://www.youtube.com/embed/abc123?playsinline=1&enablejsapi=1", AuveApiMapper.buildEmbedUrl("auve_vid|abc123"))
    }

    @Test
    fun mapper_upscalesGoogleThumbnailsOnly() {
        val google = "https://lh3.googleusercontent.com/abc=w120-h120-l90-rj"
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w720-h720-l90-rj",
            AuveApiMapper.upscaleGoogleThumbnail(google, 720),
        )
        val nonGoogle = "https://i.ytimg.com/vi/abc/hqdefault.jpg"
        assertEquals(nonGoogle, AuveApiMapper.upscaleGoogleThumbnail(nonGoogle, 720))
    }

    @Test
    fun mapper_parsesDurationsAndLocalizedCounts() {
        assertEquals(225, AuveApiMapper.parseDurationSeconds("3:45"))
        assertEquals(3725, AuveApiMapper.parseDurationSeconds("1:02:05"))
        assertEquals(0, AuveApiMapper.parseDurationSeconds("LIVE"))

        assertEquals(1234L, AuveApiMapper.parseCountText("1,234 watching now"))
        assertEquals(1500L, AuveApiMapper.parseCountText("1,5 rb sedang menonton"))
        assertEquals(2400000L, AuveApiMapper.parseCountText("2.4M views"))
    }

    @Test
    fun mapper_classifiesIndonesianArtistTrackProperly() {
        val track = AuveApiMapper.mapTrack(
            videoId = "idTrack123",
            title = "Hati-Hati di Jalan",
            artistName = "Tulus",
            artistId = "UCtulus",
            albumName = "Manusia",
            albumId = "MPREb1",
            durationSeconds = 242,
            thumbnailUrl = "https://lh3.googleusercontent.com/x=w120-h120",
        )
        assertEquals("auve|idTrack123", track.id)
        assertEquals("auve_api", track.attribution.providerId)
        assertEquals("auveAPI", track.attribution.providerName)
        assertEquals(RegionClassification.INDONESIA, track.regionClassification)
        assertFalse(track.isPreviewOnly)
        assertTrue(track.isKnownPlayable)
    }

    @Test
    fun streamCache_honorsSafetyMarginAndExpiration() {
        var clock = 1_000_000L
        val cache = AuveAudioStreamCache(
            defaultTtlMs = 60_000L,
            safetyMarginMs = 10_000L,
            nowMs = { clock },
        )
        val info = AudioStreamInfo(
            streamUrl = "https://example.com/audio.webm",
            mimeType = "audio/webm",
            requestHeaders = mapOf("User-Agent" to "AUVE"),
        )
        cache.put("vid1", info, sourceExpiresAtEpochMs = clock + 40_000L)
        assertEquals(info, cache.get("vid1"))

        clock += 29_000L
        assertNotNull(cache.get("vid1"))

        clock += 2_000L // past (40s - 10s safety margin)
        assertNull(cache.get("vid1"))
    }

    @Test
    fun mapper_preservesBoundedRangeMetadata() {
        val stream = AuveApiMapper.mapAudioStreamInfo(
            audioUrl = "https://rr1---sn.googlevideo.com/videoplayback",
            mimeType = "audio/webm; codecs=\"opus\"",
            headers = mapOf("User-Agent" to "AUVE"),
            contentLengthBytes = 4_200_000L,
            requireBoundedRange = true,
            useRangeChunks = true,
            rangeChunkSizeBytes = 1_048_576L,
            bitrate = 128_000,
            loudnessDb = -2.4,
        )
        assertEquals("audio/webm", stream.mimeType)
        assertFalse(stream.isHls)
        assertFalse(stream.isPreviewOnly)
        assertEquals(4_200_000L, stream.contentLengthBytes)
        assertTrue(stream.shouldUseBoundedRange())
        assertEquals(128_000, stream.bitrate)
        assertEquals(-2.4, stream.loudnessDb ?: 0.0, 0.001)
    }

    @Test
    fun webParser_separatesVideosAndLiveStreams() {
        val sampleJson = """
            {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "itemSectionRenderer": {
                            "contents": [
                              {
                                "videoRenderer": {
                                  "videoId": "vid001",
                                  "title": { "runs": [{ "text": "Demo Music Video" }] },
                                  "ownerText": { "runs": [{ "text": "AUVE Channel", "navigationEndpoint": { "browseEndpoint": { "browseId": "UC001" } } }] },
                                  "lengthText": { "simpleText": "4:12" },
                                  "viewCountText": { "simpleText": "12,345 views" },
                                  "thumbnail": { "thumbnails": [{ "url": "https://i.ytimg.com/vi/vid001/hqdefault.jpg" }] }
                                }
                              },
                              {
                                "videoRenderer": {
                                  "videoId": "live001",
                                  "title": { "runs": [{ "text": "24/7 Chill Radio" }] },
                                  "ownerText": { "runs": [{ "text": "Radio Live" }] },
                                  "viewCountText": { "runs": [{ "text": "1.2K watching now" }] },
                                  "badges": [{ "metadataBadgeRenderer": { "style": "BADGE_STYLE_TYPE_LIVE_NOW", "label": "LIVE" } }],
                                  "thumbnail": { "thumbnails": [{ "url": "https://i.ytimg.com/vi/live001/hqdefault.jpg" }] }
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val videos = AuveApiWebParser.parseVideos(sampleJson, category = "Music", limit = 10)
        assertEquals(1, videos.size)
        assertEquals("auve_vid|vid001", videos[0].id)
        assertEquals(252, videos[0].durationSeconds)
        assertEquals(12345L, videos[0].viewCount)
        assertEquals(MediaSourcePlatform.YOUTUBE, videos[0].platform)
        assertEquals(PlaybackIntegrationType.OFFICIAL_EMBED, videos[0].integrationType)

        val lives = AuveApiWebParser.parseLiveStreams(sampleJson, category = "Music", limit = 10)
        assertEquals(1, lives.size)
        assertEquals("auve_live|live001", lives[0].id)
        assertEquals(1200, lives[0].viewerCount)
        assertEquals(LiveStreamStatus.LIVE, lives[0].status)
    }

    @Test
    fun fallbackLyricsProvider_fallsThroughToSecondProvider() = runTest {
        val sampleTrack = AuveApiMapper.mapTrack(
            videoId = "abc",
            title = "Song",
            artistName = "Artist",
            artistId = null,
        )
        val expected = TrackLyrics(
            trackTitle = "Song",
            artistName = "Artist",
            sourceName = "LRCLIB Synced",
            lines = listOf(LyricsLine(1000L, "Hello world")),
            isSynced = true,
        )
        val failing = object : LyricsProvider {
            override suspend fun getLyrics(track: Track): AppResult<TrackLyrics> =
                AppResult.Failure(AppError.NotFound("Missing"))
        }
        val succeeding = object : LyricsProvider {
            override suspend fun getLyrics(track: Track): AppResult<TrackLyrics> =
                AppResult.Success(expected)
        }
        val combined = FallbackLyricsProvider(listOf(failing, succeeding))
        val res = combined.getLyrics(sampleTrack)
        assertTrue(res is AppResult.Success)
        assertEquals(expected, (res as AppResult.Success).data)
    }
}
