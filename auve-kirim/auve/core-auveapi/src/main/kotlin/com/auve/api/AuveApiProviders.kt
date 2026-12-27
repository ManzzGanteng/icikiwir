package com.auve.api

import com.auve.core.common.AppError
import com.auve.core.common.AppResult
import com.auve.core.common.AuveDispatchers
import com.auve.core.model.Album
import com.auve.core.model.Artist
import com.auve.core.model.AudioStreamInfo
import com.auve.core.model.LiveStreamItem
import com.auve.core.model.MediaQualityOption
import com.auve.core.model.PlaybackIntegrationType
import com.auve.core.model.Playlist
import com.auve.core.model.Track
import com.auve.core.model.VideoItem
import com.auve.core.provider.LiveProvider
import com.auve.core.provider.LyricsProvider
import com.auve.core.provider.MusicProvider
import com.auve.core.provider.MusicSearchFilters
import com.auve.core.provider.SearchResults
import com.auve.core.provider.TrackLyrics
import com.auve.core.provider.VideoProvider
import com.metrolist.innertubex.pages.AlbumItem
import com.metrolist.innertubex.pages.ArtistItem
import com.metrolist.innertubex.pages.PlaylistItem
import com.metrolist.innertubex.pages.SearchFilter
import com.metrolist.innertubex.pages.SongItem
import com.metrolist.innertubex.pages.YTItem
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * [MusicProvider] implementation backed by auveAPI (InnerTubeX guest mode).
 */
internal class AuveApiMusicProvider(
    private val engine: AuveInnerTubeEngine,
    private val dispatchers: AuveDispatchers,
) : MusicProvider {

    override val providerId: String = AuveApiConfig.PROVIDER_ID
    override val providerDisplayName: String = AuveApiConfig.PROVIDER_DISPLAY_NAME

    override suspend fun getTrendingTracks(
        genre: String?,
        limit: Int,
        offset: Int,
    ): AppResult<List<Track>> = withContext(dispatchers.io) {
        runCatchingResult("trending tracks") {
            val cleanGenre = genre?.trim().orEmpty()
            val songs: List<SongItem> = if (cleanGenre.isNotEmpty() && !cleanGenre.equals("All", ignoreCase = true)) {
                engine.searchPage(cleanGenre, SearchFilter.SONGS).items.filterIsInstance<SongItem>()
            } else {
                val chartsSongs = runCatching { engine.charts() }.getOrNull()
                    ?.sections.orEmpty()
                    .flatMap { it.items }
                    .filterIsInstance<SongItem>()
                chartsSongs.ifEmpty {
                    runCatching { engine.home() }.getOrNull()
                        ?.sections.orEmpty()
                        .flatMap { it.items }
                        .filterIsInstance<SongItem>()
                }
            }
            songs.drop(offset.coerceAtLeast(0))
                .map(::mapSongItem)
                .distinctBy { it.id }
                .take(limit)
        }
    }

    override suspend fun getNewReleases(limit: Int): AppResult<List<Track>> =
        withContext(dispatchers.io) {
            runCatchingResult("new releases") {
                val fromHome = runCatching { engine.home() }.getOrNull()
                    ?.sections.orEmpty()
                    .filter { sec ->
                        val t = sec.title.orEmpty()
                        t.contains("new", ignoreCase = true) ||
                            t.contains("release", ignoreCase = true) ||
                            t.contains("baru", ignoreCase = true) ||
                            t.contains("rilis", ignoreCase = true)
                    }
                    .flatMap { it.items }
                    .filterIsInstance<SongItem>()
                val pool = fromHome.ifEmpty {
                    engine.searchPage("new music releases", SearchFilter.SONGS).items.filterIsInstance<SongItem>()
                }
                pool.map(::mapSongItem).distinctBy { it.id }.take(limit)
            }
        }

    override suspend fun getPopularArtists(limit: Int): AppResult<List<Artist>> =
        withContext(dispatchers.io) {
            runCatchingResult("popular artists") {
                val fromCharts = runCatching { engine.charts() }.getOrNull()
                    ?.sections.orEmpty()
                    .flatMap { it.items }
                    .filterIsInstance<ArtistItem>()
                val pool = fromCharts.ifEmpty {
                    engine.searchPage("top artists", SearchFilter.ARTISTS).items.filterIsInstance<ArtistItem>()
                }
                pool.map(::mapArtistItem).distinctBy { it.id }.take(limit)
            }
        }

    override suspend fun getFeaturedPlaylists(limit: Int): AppResult<List<Playlist>> =
        withContext(dispatchers.io) {
            runCatchingResult("featured playlists") {
                val fromHome = runCatching { engine.home() }.getOrNull()
                    ?.sections.orEmpty()
                    .flatMap { it.items }
                    .filterIsInstance<PlaylistItem>()
                val pool = fromHome.ifEmpty {
                    engine.searchPage("top hits playlist", SearchFilter.FEATURED_PLAYLISTS)
                        .items.filterIsInstance<PlaylistItem>()
                }
                pool.map(::mapPlaylistItem).distinctBy { it.id }.take(limit)
            }
        }

    override suspend fun getRegionalPlaylists(
        regionCode: String,
        limit: Int,
    ): AppResult<List<Playlist>> = withContext(dispatchers.io) {
        runCatchingResult("regional playlists") {
            val query = if (regionCode.equals("ID", ignoreCase = true)) {
                "lagu indonesia hits playlist"
            } else {
                "top global hits playlist"
            }
            val items = engine.searchPage(query, SearchFilter.FEATURED_PLAYLISTS)
                .items.filterIsInstance<PlaylistItem>()
                .ifEmpty {
                    engine.searchPage(query, SearchFilter.COMMUNITY_PLAYLISTS)
                        .items.filterIsInstance<PlaylistItem>()
                }
            items.map(::mapPlaylistItem).distinctBy { it.id }.take(limit)
        }
    }

    override suspend fun getTrendingAlbums(
        regionCode: String,
        limit: Int,
    ): AppResult<List<Album>> = withContext(dispatchers.io) {
        runCatchingResult("trending albums") {
            val query = if (regionCode.equals("ID", ignoreCase = true)) {
                "album musik indonesia populer"
            } else {
                "top albums"
            }
            engine.searchPage(query, SearchFilter.ALBUMS)
                .items.filterIsInstance<AlbumItem>()
                .map(::mapAlbumItem)
                .distinctBy { it.id }
                .take(limit)
        }
    }

    override suspend fun search(query: String, limit: Int): AppResult<SearchResults> =
        searchWithFilters(query, MusicSearchFilters(pageSize = limit))

    override suspend fun searchWithFilters(
        query: String,
        filters: MusicSearchFilters,
    ): AppResult<SearchResults> = withContext(dispatchers.io) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext AppResult.Success(SearchResults(""))
        val limit = filters.pageSize.coerceIn(1, 30)

        runCatchingResult("search") {
            coroutineScope {
                val songsDef = async {
                    runCatching { engine.searchPage(trimmed, SearchFilter.SONGS).items.filterIsInstance<SongItem>() }
                        .getOrDefault(emptyList())
                }
                val artistsDef = async {
                    runCatching { engine.searchPage(trimmed, SearchFilter.ARTISTS).items.filterIsInstance<ArtistItem>() }
                        .getOrDefault(emptyList())
                }
                val albumsDef = async {
                    runCatching { engine.searchPage(trimmed, SearchFilter.ALBUMS).items.filterIsInstance<AlbumItem>() }
                        .getOrDefault(emptyList())
                }
                val playlistsDef = async {
                    runCatching {
                        engine.searchPage(trimmed, SearchFilter.COMMUNITY_PLAYLISTS)
                            .items.filterIsInstance<PlaylistItem>()
                    }.getOrDefault(emptyList())
                }

                SearchResults(
                    query = trimmed,
                    tracks = songsDef.await().map(::mapSongItem).distinctBy { it.id }.take(limit),
                    artists = artistsDef.await().map(::mapArtistItem).distinctBy { it.id }.take(limit.coerceAtMost(15)),
                    albums = albumsDef.await().map(::mapAlbumItem).distinctBy { it.id }.take(limit.coerceAtMost(15)),
                    playlists = playlistsDef.await().map(::mapPlaylistItem).distinctBy { it.id }.take(limit.coerceAtMost(15)),
                    hasMore = false,
                    page = filters.page,
                )
            }
        }
    }

    override suspend fun searchAlbums(query: String, limit: Int): AppResult<List<Album>> =
        withContext(dispatchers.io) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext AppResult.Success(emptyList())
            runCatchingResult("search albums") {
                engine.searchPage(trimmed, SearchFilter.ALBUMS)
                    .items.filterIsInstance<AlbumItem>()
                    .map(::mapAlbumItem)
                    .distinctBy { it.id }
                    .take(limit)
            }
        }

    override suspend fun getTrackDetails(trackId: String): AppResult<Track> =
        withContext(dispatchers.io) {
            runCatchingResult("track details") {
                val cleanId = AuveApiMapper.stripTrackPrefix(trackId)
                val queue = engine.watchQueue(cleanId)
                val item = queue.items.items.firstOrNull { it.id == cleanId }
                    ?: queue.items.items.firstOrNull()
                    ?: return@runCatchingResult AuveApiMapper.mapTrack(
                        videoId = cleanId,
                        title = "YouTube Music Track",
                        artistName = "auveAPI",
                        artistId = null,
                    )
                mapSongItem(item)
            }
        }

    override suspend fun getArtistTracks(artistId: String, limit: Int): AppResult<List<Track>> =
        withContext(dispatchers.io) {
            runCatchingResult("artist tracks") {
                val cleanId = AuveApiMapper.stripArtistPrefix(artistId)
                if (cleanId.startsWith("search_")) {
                    val query = cleanId.removePrefix("search_").replace('_', ' ')
                    return@runCatchingResult engine.searchPage(query, SearchFilter.SONGS)
                        .items.filterIsInstance<SongItem>()
                        .map(::mapSongItem)
                        .take(limit)
                }
                val page = engine.artistPage(cleanId) ?: return@runCatchingResult emptyList()
                page.sections.flatMap { it.items }
                    .filterIsInstance<SongItem>()
                    .map(::mapSongItem)
                    .distinctBy { it.id }
                    .take(limit)
            }
        }

    override suspend fun getArtistAlbums(artistId: String, limit: Int): AppResult<List<Album>> =
        withContext(dispatchers.io) {
            runCatchingResult("artist albums") {
                val cleanId = AuveApiMapper.stripArtistPrefix(artistId)
                if (cleanId.startsWith("search_")) return@runCatchingResult emptyList()
                val page = engine.artistPage(cleanId) ?: return@runCatchingResult emptyList()
                page.sections.flatMap { it.items }
                    .filterIsInstance<AlbumItem>()
                    .map(::mapAlbumItem)
                    .distinctBy { it.id }
                    .take(limit)
            }
        }

    override suspend fun getAlbumDetails(albumId: String): AppResult<Album> =
        withContext(dispatchers.io) {
            runCatchingResult("album details") {
                val page = engine.albumPage(albumId)
                    ?: throw NoSuchElementException("Album $albumId not found on auveAPI")
                val tracks = page.songs.map(::mapSongItem)
                val artistRef = page.album.artists.firstOrNull()
                AuveApiMapper.mapAlbum(
                    browseId = page.album.id,
                    title = page.album.title,
                    artistName = artistRef?.name ?: "Various Artists",
                    artistId = artistRef?.id,
                    year = page.album.year,
                    thumbnailUrl = page.album.thumbnail,
                    tracks = tracks,
                )
            }
        }

    override suspend fun getPlaylistDetails(playlistId: String): AppResult<Playlist> =
        withContext(dispatchers.io) {
            runCatchingResult("playlist details") {
                val page = engine.playlistPage(playlistId)
                    ?: throw NoSuchElementException("Playlist $playlistId not found on auveAPI")
                val tracks = page.items.items.filterIsInstance<SongItem>().map(::mapSongItem)
                AuveApiMapper.mapPlaylist(
                    playlistId = page.playlist.playlistId.ifBlank { page.playlist.id },
                    title = page.playlist.title,
                    ownerName = page.playlist.author?.name,
                    ownerId = page.playlist.author?.id,
                    description = page.description,
                    thumbnailUrl = page.playlist.thumbnail,
                    tracks = tracks,
                )
            }
        }

    override suspend fun resolveStream(track: Track): AppResult<AudioStreamInfo> =
        withContext(dispatchers.io) {
            runCatchingResult("resolve stream") {
                engine.extractAudioStream(track.id)
            }
        }

    internal fun mapSongItem(item: SongItem): Track {
        val primaryArtist = item.artists.firstOrNull()
        val combinedArtists = item.artists.mapNotNull { it.name.takeIf(String::isNotBlank) }
            .joinToString(", ")
            .ifBlank { primaryArtist?.name ?: "Unknown Artist" }
        return AuveApiMapper.mapTrack(
            videoId = item.id,
            title = item.title,
            artistName = combinedArtists,
            artistId = primaryArtist?.id,
            albumName = item.album?.name,
            albumId = item.album?.id,
            durationSeconds = item.durationSeconds,
            thumbnailUrl = item.thumbnail,
        )
    }

    private fun mapArtistItem(item: ArtistItem): Artist =
        AuveApiMapper.mapArtist(
            browseId = item.id,
            name = item.title,
            subtitle = item.subtitle,
            thumbnailUrl = item.thumbnail,
        )

    private fun mapAlbumItem(item: AlbumItem): Album {
        val artistRef = item.artists.firstOrNull()
        return AuveApiMapper.mapAlbum(
            browseId = item.id,
            title = item.title,
            artistName = item.artists.joinToString(", ") { it.name }.ifBlank { artistRef?.name ?: "Various Artists" },
            artistId = artistRef?.id,
            year = item.year,
            thumbnailUrl = item.thumbnail,
        )
    }

    private fun mapPlaylistItem(item: PlaylistItem): Playlist =
        AuveApiMapper.mapPlaylist(
            playlistId = item.playlistId.ifBlank { item.id },
            title = item.title,
            ownerName = item.author?.name,
            ownerId = item.author?.id,
            description = item.subtitle,
            thumbnailUrl = item.thumbnail,
        )

    private suspend inline fun <T> runCatchingResult(
        label: String,
        crossinline block: suspend () -> T,
    ): AppResult<T> = try {
        AppResult.Success(block())
    } catch (e: IOException) {
        AppResult.Failure(AppError.NetworkUnavailable("auveAPI $label network error: ${e.message}"), e)
    } catch (e: Exception) {
        AppResult.Failure(AppError.ProviderFailure(message = "auveAPI $label failed: ${e.message}"), e)
    }
}

/**
 * [LyricsProvider] backed by auveAPI (InnerTubeX synced & plain lyrics).
 */
internal class AuveApiLyricsProvider(
    private val engine: AuveInnerTubeEngine,
    private val dispatchers: AuveDispatchers,
) : LyricsProvider {

    override suspend fun getLyrics(track: Track): AppResult<TrackLyrics> = withContext(dispatchers.io) {
        try {
            val videoId = if (AuveApiMapper.isAuveTrackId(track.id)) {
                AuveApiMapper.stripTrackPrefix(track.id)
            } else {
                val query = "${track.title} ${track.artistName}".trim()
                if (query.isBlank()) {
                    return@withContext AppResult.Failure(AppError.NotFound("Missing track title for lyrics lookup."))
                }
                val match = runCatching {
                    engine.searchPage(query, SearchFilter.SONGS).items.filterIsInstance<SongItem>().firstOrNull()
                }.getOrNull() ?: return@withContext AppResult.Failure(
                    AppError.NotFound("No auveAPI match found for ${track.title}."),
                )
                match.id
            }

            val synced = engine.syncedLyrics(videoId)
            if (synced != null && synced.lines.isNotEmpty()) {
                val mapped = AuveApiMapper.mapSyncedLyrics(
                    trackTitle = track.title,
                    artistName = track.artistName,
                    timedLines = synced.lines.map { it.startMillis to it.text },
                )
                if (mapped != null) return@withContext AppResult.Success(mapped)
            }

            val plain = engine.plainLyrics(videoId)
            val plainText = plain?.text?.takeIf { it.isNotBlank() }
            if (plainText != null) {
                val mapped = AuveApiMapper.mapPlainLyrics(
                    trackTitle = track.title,
                    artistName = track.artistName,
                    rawText = plainText,
                )
                if (mapped != null) return@withContext AppResult.Success(mapped)
            }

            AppResult.Failure(AppError.NotFound("Lyrics not available via auveAPI for ${track.title}."))
        } catch (e: IOException) {
            AppResult.Failure(AppError.NetworkUnavailable("auveAPI lyrics unavailable"), e)
        } catch (e: Exception) {
            AppResult.Failure(AppError.ProviderFailure(message = e.message ?: "auveAPI lyrics error"), e)
        }
    }
}

/**
 * [VideoProvider] backed by auveAPI (`WEB` search + optional native stream extraction
 * with safe [PlaybackIntegrationType.OFFICIAL_EMBED] fallback).
 */
internal class AuveApiVideoProvider(
    private val engine: AuveInnerTubeEngine,
    private val config: AuveApiConfig,
    private val dispatchers: AuveDispatchers,
) : VideoProvider {

    override val providerId: String = "${AuveApiConfig.PROVIDER_ID}_video"
    override val providerDisplayName: String = AuveApiConfig.PROVIDER_DISPLAY_NAME

    override suspend fun getTrendingVideos(
        category: String?,
        limit: Int,
    ): AppResult<List<VideoItem>> {
        val cleanCat = category?.takeIf { it.isNotBlank() && !it.equals("All", ignoreCase = true) }
        val query = if (cleanCat != null) "trending $cleanCat" else "trending music video"
        return searchVideos(query, cleanCat, limit)
    }

    override suspend fun searchVideos(
        query: String,
        category: String?,
        limit: Int,
    ): AppResult<List<VideoItem>> = withContext(dispatchers.io) {
        try {
            val trimmed = query.trim().ifBlank { "trending music video" }
            val items = engine.searchWebVideos(trimmed, category, limit.coerceIn(1, 30))
            AppResult.Success(items)
        } catch (e: IOException) {
            AppResult.Failure(AppError.NetworkUnavailable("auveAPI video search error"), e)
        } catch (e: Exception) {
            AppResult.Failure(AppError.ProviderFailure(message = e.message ?: "auveAPI video search failed"), e)
        }
    }

    override suspend fun getVideoDetails(videoId: String): AppResult<VideoItem> = withContext(dispatchers.io) {
        val cleanId = AuveApiMapper.stripVideoPrefix(videoId)
        if (cleanId.isBlank()) {
            return@withContext AppResult.Failure(AppError.NotFound("Invalid auveAPI video ID."))
        }
        val baseItem = VideoItem(
            id = "${AuveApiConfig.VIDEO_ID_PREFIX}$cleanId",
            title = "YouTube Video",
            channelName = "YouTube",
            thumbnailUrl = "https://i.ytimg.com/vi/$cleanId/hqdefault.jpg",
            platform = com.auve.core.model.MediaSourcePlatform.YOUTUBE,
            integrationType = PlaybackIntegrationType.OFFICIAL_EMBED,
            embedUrl = AuveApiMapper.buildEmbedUrl(cleanId),
            watchUrl = AuveApiMapper.buildWatchUrl(cleanId),
            isAdFreeGuaranteed = false,
        )

        if (!config.enableNativeVideoExtraction) {
            return@withContext AppResult.Success(baseItem)
        }

        val extracted = engine.extractVideoStream(cleanId, isLive = false, maxHeightPx = config.maxVideoHeightPx)
            ?: return@withContext AppResult.Success(baseItem)

        val directVideoUrl = extracted.videoUrl?.takeIf { it.isNotBlank() }
        val meta = extracted.mediaMetadata
        val hlsUrl = directVideoUrl?.takeIf { it.contains(".m3u8", ignoreCase = true) }
        val qualities = if (directVideoUrl != null) {
            listOf(
                MediaQualityOption(
                    label = "${extracted.videoHeight ?: config.maxVideoHeightPx}p",
                    heightPx = extracted.videoHeight ?: config.maxVideoHeightPx,
                    streamUrl = directVideoUrl,
                ),
            )
        } else {
            emptyList()
        }

        val enriched = baseItem.copy(
            title = meta?.title?.takeIf { it.isNotBlank() } ?: baseItem.title,
            channelName = meta?.author?.takeIf { it.isNotBlank() } ?: baseItem.channelName,
            channelId = meta?.channelId ?: baseItem.channelId,
            thumbnailUrl = meta?.thumbnails?.lastOrNull()?.url ?: baseItem.thumbnailUrl,
            durationSeconds = meta?.durationSeconds?.toInt()?.coerceAtLeast(0) ?: baseItem.durationSeconds,
            viewCount = meta?.viewCount?.let(AuveApiMapper::parseCountText) ?: baseItem.viewCount,
            integrationType = if (directVideoUrl != null) {
                PlaybackIntegrationType.NATIVE_EXOPLAYER
            } else {
                PlaybackIntegrationType.OFFICIAL_EMBED
            },
            directStreamUrl = if (hlsUrl == null) directVideoUrl else null,
            hlsPlaylistUrl = hlsUrl,
            qualities = qualities,
        )
        AppResult.Success(enriched)
    }
}

/**
 * [LiveProvider] backed by auveAPI (`WEB` live search + official embed / HLS extraction).
 */
internal class AuveApiLiveProvider(
    private val engine: AuveInnerTubeEngine,
    private val config: AuveApiConfig,
    private val dispatchers: AuveDispatchers,
) : LiveProvider {

    override val providerId: String = "${AuveApiConfig.PROVIDER_ID}_live"
    override val providerDisplayName: String = AuveApiConfig.PROVIDER_DISPLAY_NAME

    override suspend fun getActiveLiveStreams(
        category: String?,
        limit: Int,
    ): AppResult<List<LiveStreamItem>> {
        val cleanCat = category?.takeIf { it.isNotBlank() && !it.equals("All", ignoreCase = true) }
        val query = when (cleanCat?.lowercase()) {
            "music" -> "live music radio"
            "gaming" -> "live gaming indonesia"
            "news" -> "live news indonesia"
            null -> "live stream music news gaming"
            else -> "live $cleanCat"
        }
        return searchLiveStreams(query, cleanCat, limit)
    }

    override suspend fun searchLiveStreams(
        query: String,
        category: String?,
        limit: Int,
    ): AppResult<List<LiveStreamItem>> = withContext(dispatchers.io) {
        try {
            val trimmed = query.trim().ifBlank { "live stream" }
            val streams = engine.searchWebLiveStreams(trimmed, category, limit.coerceIn(1, 20))
            AppResult.Success(streams)
        } catch (e: IOException) {
            AppResult.Failure(AppError.NetworkUnavailable("auveAPI live search error"), e)
        } catch (e: Exception) {
            AppResult.Failure(AppError.ProviderFailure(message = e.message ?: "auveAPI live search failed"), e)
        }
    }
}

/**
 * Tries multiple [LyricsProvider] implementations in order (e.g., auveAPI -> LRCLIB).
 */
class FallbackLyricsProvider(
    private val providers: List<LyricsProvider>,
) : LyricsProvider {
    override suspend fun getLyrics(track: Track): AppResult<TrackLyrics> {
        var lastFailure: AppResult.Failure? = null
        for (provider in providers) {
            when (val res = provider.getLyrics(track)) {
                is AppResult.Success -> return res
                is AppResult.Failure -> lastFailure = res
            }
        }
        return lastFailure ?: AppResult.Failure(AppError.NotFound("Lyrics unavailable for ${track.title}."))
    }
}
