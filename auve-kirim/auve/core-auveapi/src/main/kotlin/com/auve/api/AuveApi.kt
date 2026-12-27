package com.auve.api

import com.auve.core.common.AppResult
import com.auve.core.common.AuveDispatchers
import com.auve.core.model.Album
import com.auve.core.model.Artist
import com.auve.core.model.AudioStreamInfo
import com.auve.core.model.Playlist
import com.auve.core.model.Track
import com.auve.core.provider.LiveProvider
import com.auve.core.provider.LyricsProvider
import com.auve.core.provider.MusicProvider
import com.auve.core.provider.MusicSearchFilters
import com.auve.core.provider.SearchResults
import com.auve.core.provider.TrackLyrics
import com.auve.core.provider.VideoProvider
import com.metrolist.innertubex.pages.SongItem
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Branded guest-only API facade for AUVE (`auveAPI`), built on top of `innertubex` + `quackjs`.
 *
 * Exposes AUVE-native provider contracts ([music], [lyrics], [video], [live]) as well as
 * direct convenience methods for catalog browsing, radio queues, lyrics, search suggestions,
 * and stream resolution — all without account login or cookies.
 */
class AuveApi(
    okHttpClient: OkHttpClient,
    private val dispatchers: AuveDispatchers,
    val config: AuveApiConfig = AuveApiConfig(),
) {
    private val engine = AuveInnerTubeEngine(
        config = config,
        baseOkHttpClient = okHttpClient,
    )

    private val musicImpl = AuveApiMusicProvider(engine = engine, dispatchers = dispatchers)
    private val lyricsImpl = AuveApiLyricsProvider(engine = engine, dispatchers = dispatchers)
    private val videoImpl = AuveApiVideoProvider(engine = engine, config = config, dispatchers = dispatchers)
    private val liveImpl = AuveApiLiveProvider(engine = engine, config = config, dispatchers = dispatchers)

    val music: MusicProvider get() = musicImpl
    val lyrics: LyricsProvider get() = lyricsImpl
    val video: VideoProvider get() = videoImpl
    val live: LiveProvider get() = liveImpl

    val providerId: String = AuveApiConfig.PROVIDER_ID
    val providerDisplayName: String = AuveApiConfig.PROVIDER_DISPLAY_NAME

    suspend fun prewarm() = withContext(dispatchers.io) {
        engine.prewarm()
    }

    suspend fun search(
        query: String,
        filters: MusicSearchFilters = MusicSearchFilters(),
    ): AppResult<SearchResults> = musicImpl.searchWithFilters(query, filters)

    suspend fun getHome(limit: Int = 25): AppResult<List<Track>> =
        musicImpl.getTrendingTracks(genre = null, limit = limit, offset = 0)

    suspend fun getCharts(countryCode: String? = null, limit: Int = 25): AppResult<List<Track>> =
        withContext(dispatchers.io) {
            runCatching {
                engine.charts(countryCode)
                    .sections.flatMap { it.items }
                    .filterIsInstance<SongItem>()
                    .map(musicImpl::mapSongItem)
                    .distinctBy { it.id }
                    .take(limit)
            }.fold(
                onSuccess = { AppResult.Success(it) },
                onFailure = { AppResult.Failure(com.auve.core.common.AppError.ProviderFailure(message = it.message ?: "auveAPI charts failed"), it) },
            )
        }

    suspend fun getWatchQueue(videoId: String): AppResult<List<Track>> =
        withContext(dispatchers.io) {
            runCatching {
                engine.watchQueue(videoId)
                    .items.items
                    .map(musicImpl::mapSongItem)
            }.fold(
                onSuccess = { AppResult.Success(it) },
                onFailure = { AppResult.Failure(com.auve.core.common.AppError.ProviderFailure(message = it.message ?: "auveAPI queue failed"), it) },
            )
        }

    suspend fun getSearchSuggestions(query: String): AppResult<List<String>> =
        withContext(dispatchers.io) {
            runCatching { engine.searchSuggestions(query) }.fold(
                onSuccess = { AppResult.Success(it) },
                onFailure = { AppResult.Failure(com.auve.core.common.AppError.ProviderFailure(message = it.message ?: "auveAPI suggestions failed"), it) },
            )
        }

    suspend fun getLyrics(track: Track): AppResult<TrackLyrics> = lyricsImpl.getLyrics(track)

    suspend fun getAlbum(albumId: String): AppResult<Album> = musicImpl.getAlbumDetails(albumId)

    suspend fun getArtistTracks(artistId: String, limit: Int = 25): AppResult<List<Track>> =
        musicImpl.getArtistTracks(artistId, limit)

    suspend fun getArtistAlbums(artistId: String, limit: Int = 20): AppResult<List<Album>> =
        musicImpl.getArtistAlbums(artistId, limit)

    suspend fun getPlaylist(playlistId: String): AppResult<Playlist> =
        musicImpl.getPlaylistDetails(playlistId)

    suspend fun getPopularArtists(limit: Int = 15): AppResult<List<Artist>> =
        musicImpl.getPopularArtists(limit)

    suspend fun resolveAudioStream(
        track: Track,
        quality: AuveAudioQuality = config.audioQuality,
    ): AppResult<AudioStreamInfo> = withContext(dispatchers.io) {
        runCatching { engine.extractAudioStream(track.id, quality) }.fold(
            onSuccess = { AppResult.Success(it) },
            onFailure = { AppResult.Failure(com.auve.core.common.AppError.ProviderFailure(message = it.message ?: "auveAPI stream extraction failed"), it) },
        )
    }

    fun invalidateStreamCache(trackId: String? = null) {
        if (trackId == null) {
            engine.audioCache.clear()
            engine.videoStreamCache.clear()
        } else {
            engine.audioCache.invalidate(AuveApiMapper.stripTrackPrefix(trackId))
            engine.videoStreamCache.invalidate(AuveApiMapper.stripVideoPrefix(trackId))
        }
    }

    fun close() {
        engine.close()
    }
}
