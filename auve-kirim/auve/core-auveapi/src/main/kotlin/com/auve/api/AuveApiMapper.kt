package com.auve.api

import com.auve.core.discovery.AuveRegionalDiscoveryEngine
import com.auve.core.model.Album
import com.auve.core.model.Artist
import com.auve.core.model.ArtworkSet
import com.auve.core.model.AudioStreamInfo
import com.auve.core.model.Playlist
import com.auve.core.model.RegionClassification
import com.auve.core.model.Track
import com.auve.core.model.TrackPlayability
import com.auve.core.provider.LyricsLine
import com.auve.core.provider.TrackLyrics

/**
 * Pure Kotlin mapping & normalization utilities for auveAPI (independent of InnerTubeX
 * bytecode so unit tests run cleanly on any JVM).
 */
object AuveApiMapper {

    fun stripTrackPrefix(id: String): String =
        id.removePrefix(AuveApiConfig.TRACK_ID_PREFIX)
            .removePrefix("yt|")
            .removePrefix("ytpub|")
            .trim()

    fun stripArtistPrefix(id: String): String =
        id.removePrefix(AuveApiConfig.ARTIST_ID_PREFIX).trim()

    fun stripAlbumPrefix(id: String): String =
        id.removePrefix(AuveApiConfig.ALBUM_ID_PREFIX).trim()

    fun stripPlaylistPrefix(id: String): String =
        id.removePrefix(AuveApiConfig.PLAYLIST_ID_PREFIX).trim()

    fun stripVideoPrefix(id: String): String =
        id.removePrefix(AuveApiConfig.VIDEO_ID_PREFIX)
            .removePrefix(AuveApiConfig.LIVE_ID_PREFIX)
            .removePrefix("ytpub|")
            .removePrefix("yt|")
            .trim()

    fun isAuveTrackId(id: String): Boolean = id.startsWith(AuveApiConfig.TRACK_ID_PREFIX)
    fun isAuveArtistId(id: String): Boolean = id.startsWith(AuveApiConfig.ARTIST_ID_PREFIX)
    fun isAuveAlbumId(id: String): Boolean = id.startsWith(AuveApiConfig.ALBUM_ID_PREFIX)
    fun isAuvePlaylistId(id: String): Boolean = id.startsWith(AuveApiConfig.PLAYLIST_ID_PREFIX)
    fun isAuveVideoId(id: String): Boolean = id.startsWith(AuveApiConfig.VIDEO_ID_PREFIX)
    fun isAuveLiveId(id: String): Boolean = id.startsWith(AuveApiConfig.LIVE_ID_PREFIX)

    fun toArtworkSet(rawThumbnailUrl: String?): ArtworkSet {
        val clean = rawThumbnailUrl?.trim()?.takeIf { it.isNotBlank() } ?: return ArtworkSet()
        val large = upscaleGoogleThumbnail(clean, targetSize = 720)
        val medium = upscaleGoogleThumbnail(clean, targetSize = 360)
        return ArtworkSet(
            smallUrl = clean,
            mediumUrl = medium,
            largeUrl = large,
        )
    }

    /**
     * Upgrades Google/YouTube Music `lh3.googleusercontent.com` or `yt3.ggpht.com`
     * thumbnail size tokens (`=w120-h120-...` / `=s120-...`) for crisp full-res artwork.
     */
    fun upscaleGoogleThumbnail(url: String, targetSize: Int): String {
        val isGoogleThumb = url.contains("googleusercontent.com") || url.contains("ggpht.com")
        if (!isGoogleThumb) return url
        return url
            .replace(Regex("""=w\d+-h\d+"""), "=w$targetSize-h$targetSize")
            .replace(Regex("""=s\d+"""), "=s$targetSize")
    }

    fun buildWatchUrl(videoId: String): String =
        "https://www.youtube.com/watch?v=${stripVideoPrefix(videoId)}"

    fun buildMusicWatchUrl(videoId: String): String =
        "https://music.youtube.com/watch?v=${stripTrackPrefix(videoId)}"

    fun buildEmbedUrl(videoId: String): String =
        "https://www.youtube.com/embed/${stripVideoPrefix(videoId)}?playsinline=1&enablejsapi=1"

    fun parseDurationSeconds(text: String?): Int {
        val clean = text?.trim()?.takeIf { it.isNotBlank() } ?: return 0
        if (clean.equals("LIVE", ignoreCase = true)) return 0
        val parts = clean.split(':').mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60 + parts[1]).coerceAtLeast(0)
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]).coerceAtLeast(0)
            else -> 0
        }
    }

    fun parseCountText(raw: String?): Long {
        val text = raw?.lowercase()?.trim()?.takeIf { it.isNotBlank() } ?: return 0L
        val normalized = text
            .replace("watching now", "")
            .replace("watching", "")
            .replace("sedang menonton", "")
            .replace("views", "")
            .replace("x ditonton", "")
            .replace("ditonton", "")
            .replace("view", "")
            .trim()
        val match = Regex("""([\d.,]+)\s*([kmb]|rb|jt|m)?""").find(normalized) ?: return 0L
        val numericRaw = match.groupValues[1]
        val suffix = match.groupValues[2]
        val base = when {
            suffix.isNotEmpty() -> numericRaw.replace(',', '.').toDoubleOrNull() ?: return 0L
            else -> numericRaw.replace(".", "").replace(",", "").toDoubleOrNull() ?: return 0L
        }
        val multiplier = when (suffix) {
            "k", "rb" -> 1_000.0
            "m", "jt" -> 1_000_000.0
            "b" -> 1_000_000_000.0
            else -> 1.0
        }
        return (base * multiplier).toLong().coerceAtLeast(0L)
    }

    fun mapTrack(
        videoId: String,
        title: String,
        artistName: String,
        artistId: String?,
        albumName: String? = null,
        albumId: String? = null,
        durationSeconds: Int? = null,
        thumbnailUrl: String? = null,
    ): Track {
        val cleanVideoId = stripTrackPrefix(videoId)
        val cleanArtistName = artistName.trim().ifBlank { "Unknown Artist" }
        val cleanArtistId = artistId?.takeIf { it.isNotBlank() }
            ?.let { "${AuveApiConfig.ARTIST_ID_PREFIX}${stripArtistPrefix(it)}" }
            ?: "${AuveApiConfig.ARTIST_ID_PREFIX}search_${cleanArtistName.lowercase().replace(' ', '_')}"

        val draft = Track(
            id = "${AuveApiConfig.TRACK_ID_PREFIX}$cleanVideoId",
            title = title.trim().ifBlank { "Untitled Track" },
            artistName = cleanArtistName,
            artistId = cleanArtistId,
            albumName = albumName?.takeIf { it.isNotBlank() },
            albumId = albumId?.takeIf { it.isNotBlank() }
                ?.let { "${AuveApiConfig.ALBUM_ID_PREFIX}${stripAlbumPrefix(it)}" },
            durationSeconds = (durationSeconds ?: 0).coerceAtLeast(0),
            artwork = toArtworkSet(thumbnailUrl ?: "https://i.ytimg.com/vi/$cleanVideoId/hqdefault.jpg"),
            isPreviewOnly = false,
            playability = TrackPlayability.PLAYABLE,
            attribution = AuveApiConfig.ATTRIBUTION.copy(
                permalinkUrl = buildMusicWatchUrl(cleanVideoId),
            ),
        )
        return AuveRegionalDiscoveryEngine.classifyTrack(draft)
    }

    fun mapArtist(
        browseId: String,
        name: String,
        subtitle: String? = null,
        thumbnailUrl: String? = null,
    ): Artist {
        val cleanId = stripArtistPrefix(browseId)
        val draft = Artist(
            id = "${AuveApiConfig.ARTIST_ID_PREFIX}$cleanId",
            name = name.trim().ifBlank { "Unknown Artist" },
            handle = name.trim().lowercase().replace(Regex("""[^a-z0-9]+"""), "").ifBlank { cleanId },
            avatar = toArtworkSet(thumbnailUrl),
            coverImage = toArtworkSet(thumbnailUrl),
            followerCount = parseCountText(subtitle).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            bio = subtitle?.takeIf { it.isNotBlank() },
            providerId = AuveApiConfig.PROVIDER_ID,
            regionClassification = RegionClassification.UNKNOWN_UNVERIFIED,
        )
        return AuveRegionalDiscoveryEngine.classifyArtist(draft)
    }

    fun mapAlbum(
        browseId: String,
        title: String,
        artistName: String,
        artistId: String?,
        year: Int? = null,
        thumbnailUrl: String? = null,
        tracks: List<Track> = emptyList(),
    ): Album {
        val cleanId = stripAlbumPrefix(browseId)
        val cleanArtistName = artistName.trim().ifBlank { "Various Artists" }
        val cleanArtistId = artistId?.takeIf { it.isNotBlank() }
            ?.let { "${AuveApiConfig.ARTIST_ID_PREFIX}${stripArtistPrefix(it)}" }
            ?: "${AuveApiConfig.ARTIST_ID_PREFIX}search_${cleanArtistName.lowercase().replace(' ', '_')}"
        val draft = Album(
            id = "${AuveApiConfig.ALBUM_ID_PREFIX}$cleanId",
            title = title.trim().ifBlank { "Untitled Album" },
            artistName = cleanArtistName,
            artistId = cleanArtistId,
            artwork = toArtworkSet(thumbnailUrl),
            trackCount = tracks.size,
            releaseYear = year,
            releaseDateIso = year?.toString(),
            tracks = tracks,
            attribution = AuveApiConfig.ATTRIBUTION.copy(
                permalinkUrl = "https://music.youtube.com/browse/$cleanId",
            ),
        )
        return AuveRegionalDiscoveryEngine.classifyAlbum(draft)
    }

    fun mapPlaylist(
        playlistId: String,
        title: String,
        ownerName: String? = null,
        ownerId: String? = null,
        description: String? = null,
        thumbnailUrl: String? = null,
        tracks: List<Track> = emptyList(),
    ): Playlist {
        val cleanId = stripPlaylistPrefix(playlistId)
        val draft = Playlist(
            id = "${AuveApiConfig.PLAYLIST_ID_PREFIX}$cleanId",
            name = title.trim().ifBlank { "Untitled Playlist" },
            description = description?.takeIf { it.isNotBlank() },
            ownerName = ownerName?.takeIf { it.isNotBlank() } ?: AuveApiConfig.PROVIDER_DISPLAY_NAME,
            ownerId = ownerId?.takeIf { it.isNotBlank() },
            artwork = toArtworkSet(thumbnailUrl),
            trackCount = tracks.size,
            totalDurationSeconds = tracks.sumOf { it.durationSeconds },
            tracks = tracks,
            isUserCreated = false,
            providerId = AuveApiConfig.PROVIDER_ID,
        )
        return AuveRegionalDiscoveryEngine.classifyPlaylist(draft)
    }

    fun mapPlainLyrics(
        trackTitle: String,
        artistName: String,
        rawText: String,
    ): TrackLyrics? {
        val lines = rawText.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { LyricsLine(timestampMs = null, text = it) }
        if (lines.isEmpty()) return null
        return TrackLyrics(
            trackTitle = trackTitle,
            artistName = artistName,
            sourceName = "${AuveApiConfig.PROVIDER_DISPLAY_NAME} Lyrics",
            lines = lines,
            isSynced = false,
        )
    }

    fun mapSyncedLyrics(
        trackTitle: String,
        artistName: String,
        timedLines: List<Pair<Long, String>>,
    ): TrackLyrics? {
        val lines = timedLines
            .filter { (_, text) -> text.isNotBlank() }
            .map { (startMs, text) -> LyricsLine(timestampMs = startMs.coerceAtLeast(0L), text = text.trim()) }
        if (lines.isEmpty()) return null
        return TrackLyrics(
            trackTitle = trackTitle,
            artistName = artistName,
            sourceName = "${AuveApiConfig.PROVIDER_DISPLAY_NAME} Synced",
            lines = lines,
            isSynced = true,
        )
    }

    fun mapAudioStreamInfo(
        audioUrl: String,
        mimeType: String?,
        headers: Map<String, String>,
        contentLengthBytes: Long? = null,
        requireBoundedRange: Boolean = false,
        useRangeChunks: Boolean = false,
        rangeChunkSizeBytes: Long = 0L,
        bitrate: Int? = null,
        loudnessDb: Double? = null,
    ): AudioStreamInfo {
        val cleanMime = mimeType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
        val isHls = cleanMime.equals("application/vnd.apple.mpegurl", ignoreCase = true) ||
            cleanMime.equals("application/x-mpegurl", ignoreCase = true) ||
            audioUrl.contains(".m3u8", ignoreCase = true)
        return AudioStreamInfo(
            streamUrl = audioUrl,
            mimeType = cleanMime,
            isHls = isHls,
            isPreviewOnly = false,
            requestHeaders = headers,
            contentLengthBytes = contentLengthBytes?.takeIf { it > 0L },
            requireBoundedRange = requireBoundedRange,
            useRangeChunks = useRangeChunks,
            rangeChunkSizeBytes = rangeChunkSizeBytes.coerceAtLeast(0L),
            bitrate = bitrate?.takeIf { it > 0 },
            loudnessDb = loudnessDb,
        )
    }

    fun normalizeRegionCode(raw: String?): String {
        val upper = raw?.trim()?.uppercase().orEmpty()
        return when {
            upper.isEmpty() || upper == "GLOBAL" -> "US"
            upper.length == 2 -> upper
            else -> "ID"
        }
    }

    fun defaultLanguageForRegion(regionCode: String): String =
        if (regionCode.equals("ID", ignoreCase = true)) "id" else "en"
}
