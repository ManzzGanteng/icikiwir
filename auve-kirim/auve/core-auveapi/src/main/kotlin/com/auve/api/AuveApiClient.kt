package com.auve.api

import com.auve.core.model.AudioStreamInfo
import com.auve.core.model.LiveStreamItem
import com.auve.core.model.VideoItem
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.ExtractedStream
import com.metrolist.innertubex.extraction.InnerTubeExtractor
import com.metrolist.innertubex.extraction.YtConfigParserImpl
import com.metrolist.innertubex.extraction.generateClientPlaybackNonce
import com.metrolist.innertubex.extraction.strategy.ContentAwareFallbackStrategy
import com.metrolist.innertubex.models.YouTubeClient
import com.metrolist.innertubex.models.YouTubeLocale
import com.metrolist.innertubex.pages.AlbumPage
import com.metrolist.innertubex.pages.ArtistPage
import com.metrolist.innertubex.pages.BrowsePage
import com.metrolist.innertubex.pages.Lyrics
import com.metrolist.innertubex.pages.PlaylistPage
import com.metrolist.innertubex.pages.SearchFilter
import com.metrolist.innertubex.pages.SearchPage
import com.metrolist.innertubex.pages.SyncedLyrics
import com.metrolist.innertubex.pages.WatchQueue
import com.metrolist.innertubex.pages.albumPage
import com.metrolist.innertubex.pages.artistPage
import com.metrolist.innertubex.pages.charts
import com.metrolist.innertubex.pages.home
import com.metrolist.innertubex.pages.lyricsForVideo
import com.metrolist.innertubex.pages.moodsAndGenres
import com.metrolist.innertubex.pages.playlistPage
import com.metrolist.innertubex.pages.searchPage
import com.metrolist.innertubex.pages.syncedLyricsForVideo
import com.metrolist.innertubex.pages.watchQueue
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient

/**
 * Internal guest-only InnerTubeX engine powering [AuveApi].
 * Strictly avoids cookies/account login and shares AUVE's [OkHttpClient] connection pool.
 */
internal class AuveInnerTubeEngine(
    private val config: AuveApiConfig,
    baseOkHttpClient: OkHttpClient,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        explicitNulls = false
    }

    private val ktorClient: HttpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = baseOkHttpClient.newBuilder()
                .cache(null)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
        install(ContentNegotiation) {
            json(json)
        }
        install(ContentEncoding) {
            gzip()
            deflate()
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 25_000
            socketTimeoutMillis = 25_000
        }
        expectSuccess = false
    }

    val innerTube: InnerTube = InnerTube(httpClient = ktorClient).apply {
        cookie = null
        useLoginForBrowse = false
        locale = YouTubeLocale(
            gl = AuveApiMapper.normalizeRegionCode(config.defaultRegionCode),
            hl = config.defaultLanguageCode,
        )
    }

    private val cipherService = YouTubeCipherService(httpClient = ktorClient)
    private val configParser = YtConfigParserImpl(
        httpClient = ktorClient,
        innerTube = innerTube,
        cipherService = cipherService,
    )
    private val extractor = InnerTubeExtractor(
        configParser = configParser,
        cipherService = cipherService,
        innerTube = innerTube,
        fallbackStrategy = ContentAwareFallbackStrategy(),
    )

    val audioCache = AuveAudioStreamCache(
        defaultTtlMs = config.defaultStreamCacheTtlMs,
        safetyMarginMs = config.streamCacheSafetyMarginMs,
    )
    val videoStreamCache = AuveApiStreamCache<ExtractedStream>(
        defaultTtlMs = config.defaultStreamCacheTtlMs,
        safetyMarginMs = config.streamCacheSafetyMarginMs,
    )

    suspend fun syncLocaleFromFlow() {
        val rawRegion = runCatching { config.regionFlow.first() }.getOrDefault(config.defaultRegionCode)
        val gl = AuveApiMapper.normalizeRegionCode(rawRegion)
        val hl = AuveApiMapper.defaultLanguageForRegion(gl)
        if (innerTube.locale.gl != gl || innerTube.locale.hl != hl) {
            innerTube.locale = YouTubeLocale(gl = gl, hl = hl)
        }
    }

    suspend fun prewarm() {
        runCatching { extractor.prewarm() }
    }

    suspend fun home(): BrowsePage {
        syncLocaleFromFlow()
        return innerTube.home()
    }

    suspend fun charts(countryCode: String? = null): BrowsePage {
        syncLocaleFromFlow()
        val target = countryCode?.let { AuveApiMapper.normalizeRegionCode(it) } ?: innerTube.locale.gl
        return innerTube.charts(target)
    }

    suspend fun moodsAndGenres(): BrowsePage {
        syncLocaleFromFlow()
        return innerTube.moodsAndGenres()
    }

    suspend fun searchPage(query: String, filter: SearchFilter? = null): SearchPage {
        syncLocaleFromFlow()
        return innerTube.searchPage(query = query, filter = filter)
    }

    suspend fun artistPage(artistId: String): ArtistPage? {
        syncLocaleFromFlow()
        return innerTube.artistPage(AuveApiMapper.stripArtistPrefix(artistId))
    }

    suspend fun albumPage(albumId: String): AlbumPage? {
        syncLocaleFromFlow()
        return innerTube.albumPage(AuveApiMapper.stripAlbumPrefix(albumId))
    }

    suspend fun playlistPage(playlistId: String): PlaylistPage? {
        syncLocaleFromFlow()
        return innerTube.playlistPage(AuveApiMapper.stripPlaylistPrefix(playlistId))
    }

    suspend fun watchQueue(videoId: String): WatchQueue {
        syncLocaleFromFlow()
        return innerTube.watchQueue(AuveApiMapper.stripTrackPrefix(videoId))
    }

    suspend fun syncedLyrics(videoId: String): SyncedLyrics? {
        syncLocaleFromFlow()
        return runCatching { innerTube.syncedLyricsForVideo(AuveApiMapper.stripTrackPrefix(videoId)) }.getOrNull()
    }

    suspend fun plainLyrics(videoId: String): Lyrics? {
        syncLocaleFromFlow()
        return runCatching { innerTube.lyricsForVideo(AuveApiMapper.stripTrackPrefix(videoId)) }.getOrNull()
    }

    suspend fun searchSuggestions(query: String): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        syncLocaleFromFlow()
        val raw = innerTube.getSearchSuggestions(
            YouTubeClient.WEB_REMIX,
            trimmed,
            false,
        ).bodyAsText()
        return parseSearchSuggestions(raw)
    }

    suspend fun searchWebVideos(query: String, category: String?, limit: Int): List<VideoItem> {
        syncLocaleFromFlow()
        val raw = innerTube.search(
            client = YouTubeClient.WEB,
            query = query,
            params = AuveApiConfig.YT_SEARCH_FILTER_VIDEO,
            continuation = null,
            setLogin = false,
        ).bodyAsText()
        return AuveApiWebParser.parseVideos(rawJson = raw, category = category, limit = limit)
    }

    suspend fun searchWebLiveStreams(query: String, category: String?, limit: Int): List<LiveStreamItem> {
        syncLocaleFromFlow()
        val raw = innerTube.search(
            client = YouTubeClient.WEB,
            query = query,
            params = AuveApiConfig.YT_SEARCH_FILTER_LIVE,
            continuation = null,
            setLogin = false,
        ).bodyAsText()
        return AuveApiWebParser.parseLiveStreams(rawJson = raw, category = category, limit = limit)
    }

    suspend fun extractAudioStream(
        videoId: String,
        quality: AuveAudioQuality = config.audioQuality,
    ): AudioStreamInfo {
        val cleanId = AuveApiMapper.stripTrackPrefix(videoId)
        audioCache.get(cleanId)?.let { return it }
        syncLocaleFromFlow()

        val extracted = extractor.extract(
            cleanId,
            ContentHints(wantVideo = false),
            emptySet(),
            quality.toInnerTubeQuality(),
            generateClientPlaybackNonce(),
        ) ?: throw IllegalStateException("auveAPI could not resolve audio stream for $cleanId")
        val url = extracted.audioUrl.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("auveAPI returned empty audio URL for $cleanId")
        val info = AuveApiMapper.mapAudioStreamInfo(
            audioUrl = url,
            mimeType = extracted.mimeType,
            headers = extracted.headers,
            contentLengthBytes = extracted.contentLengthBytes,
            requireBoundedRange = extracted.requireBoundedRange,
            useRangeChunks = extracted.useRangeChunks,
            rangeChunkSizeBytes = extracted.rangeChunkSizeBytes,
            bitrate = extracted.bitrate,
            loudnessDb = extracted.loudnessDb,
        )
        val expiryMs = runCatching { extracted.expiresAt?.toEpochMilliseconds() }.getOrNull()
        audioCache.put(cleanId, info, expiryMs)
        return info
    }

    suspend fun extractVideoStream(
        videoId: String,
        isLive: Boolean = false,
        maxHeightPx: Int = config.maxVideoHeightPx,
    ): ExtractedStream? {
        val cleanId = AuveApiMapper.stripVideoPrefix(videoId)
        videoStreamCache.get(cleanId)?.let { return it }
        syncLocaleFromFlow()

        val extracted = runCatching {
            extractor.extract(
                cleanId,
                ContentHints(
                    isLive = if (isLive) true else null,
                    wantVideo = true,
                    maxVideoHeight = maxHeightPx,
                ),
                emptySet(),
                AudioQuality.AUTO,
                generateClientPlaybackNonce(),
            )
        }.getOrNull() ?: return null

        val expiryMs = runCatching { extracted.expiresAt?.toEpochMilliseconds() }.getOrNull()
        videoStreamCache.put(cleanId, extracted, expiryMs)
        return extracted
    }

    fun close() {
        runCatching { ktorClient.close() }
    }

    private fun AuveAudioQuality.toInnerTubeQuality(): AudioQuality = when (this) {
        AuveAudioQuality.AUTO -> AudioQuality.AUTO
        AuveAudioQuality.LOW -> AudioQuality.LOW
        AuveAudioQuality.HIGH -> AudioQuality.HIGH
        AuveAudioQuality.MP4 -> AudioQuality.MP4
    }

    private fun parseSearchSuggestions(rawJson: String): List<String> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return emptyList()
        val contents = root["contents"] as? JsonArray ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (item in contents) {
            val suggestions = (item as? JsonObject)
                ?.get("searchSuggestionsSectionRenderer")
                ?.let { it as? JsonObject }
                ?.get("contents") as? JsonArray
                ?: continue
            for (s in suggestions) {
                val renderer = (s as? JsonObject)
                    ?.get("searchSuggestionRenderer") as? JsonObject
                    ?: continue
                val text = renderer["suggestion"]
                    ?.let { it as? JsonObject }
                    ?.get("runs")
                    ?.let { it as? JsonArray }
                    ?.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
                    ?.joinToString("")
                    ?.trim()
                if (!text.isNullOrBlank()) out += text
            }
        }
        return out.toList()
    }
}
