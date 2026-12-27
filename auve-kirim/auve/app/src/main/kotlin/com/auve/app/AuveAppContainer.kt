package com.auve.app

import android.content.Context
import com.auve.core.apps.DropAlertRepository
import com.auve.core.apps.PodcastRepository
import com.auve.core.common.AuveDispatchers
import com.auve.core.common.DefaultAuveDispatchers
import com.auve.core.database.CoreDatabaseFactory
import com.auve.core.importer.ImportedPlaylistRepository
import com.auve.core.network.CoreNetworkFactory
import com.auve.core.network.providers.LocalDeviceMusicProvider
import com.auve.core.network.providers.PodcastRssProvider
import com.auve.core.network.providers.PublicPlaylistFetcher
import com.auve.core.network.social.SupabaseRealtimeBridge
import com.auve.core.player.AmbientAudioEngine
import com.auve.core.player.AuveVideoController
import com.auve.core.player.CorePlayerFactory
import com.auve.core.player.EqualizerController
import com.auve.core.player.PlaybackController
import com.auve.core.provider.LyricsProvider
import com.auve.core.provider.MusicProvider
import com.auve.core.provider.VideoProvider
import com.auve.core.repository.HistoryRepository
import com.auve.core.repository.LibraryRepository
import com.auve.core.repository.PreferencesRepository
import com.auve.core.repository.VideoLibraryRepository
import com.auve.core.scrobble.ScrobbleClient
import com.auve.core.social.SocialLocalRepository
import kotlinx.coroutines.flow.map
import okhttp3.OkHttpClient

/**
 * Typed manual dependency container for AUVE wiring Room, DataStore, Audius/PeerTube/Optional
 * network providers, and Media3 playback engines cleanly behind :core contracts.
 */
class AuveAppContainer(context: Context) {
    private val appContext: Context = context.applicationContext
    val dispatchers: AuveDispatchers = DefaultAuveDispatchers

    private val databaseFactory = CoreDatabaseFactory(appContext, dispatchers)

    val preferencesRepository: PreferencesRepository
        get() = databaseFactory.preferencesRepository

    val libraryRepository: LibraryRepository
        get() = databaseFactory.libraryRepository

    val historyRepository: HistoryRepository
        get() = databaseFactory.historyRepository

    val videoLibraryRepository: VideoLibraryRepository
        get() = databaseFactory.videoLibraryRepository

    val importedPlaylistRepository: ImportedPlaylistRepository
        get() = databaseFactory.importedPlaylistRepository

    val podcastRepository: PodcastRepository
        get() = databaseFactory.podcastRepository

    val dropAlertRepository: DropAlertRepository
        get() = databaseFactory.dropAlertRepository

    val socialLocalRepository: SocialLocalRepository
        get() = databaseFactory.socialLocalRepository

    private val networkFactory by lazy {
        CoreNetworkFactory(
            dispatchers = dispatchers,
            credentialsFlow = preferencesRepository.providerCredentials,
            appName = BuildConfig.AUDIUS_APP_NAME,
            cacheDir = appContext.cacheDir,
            regionFlow = preferencesRepository.algorithmSettings.map { it.preferredRegion },
            context = appContext,
            preferFullStreamsFlow = preferencesRepository.appearanceSettings.map { it.preferFullLengthStreams },
            scrobbleSettingsFlow = preferencesRepository.scrobbleSettings,
            socialSettingsFlow = preferencesRepository.socialBackendSettings,
        )
    }

    val sharedHttpClient: OkHttpClient
        get() = networkFactory.okHttpClient

    val localDeviceMusicProvider: LocalDeviceMusicProvider?
        get() = networkFactory.localDeviceMusicProvider

    val musicProvider: MusicProvider
        get() = networkFactory.musicProvider

    val lyricsProvider: LyricsProvider
        get() = networkFactory.lyricsProvider

    val videoProvider: VideoProvider
        get() = networkFactory.videoProvider

    val scrobbleClient: ScrobbleClient
        get() = networkFactory.scrobbleClient

    val publicPlaylistFetcher: PublicPlaylistFetcher
        get() = networkFactory.publicPlaylistFetcher

    val podcastRssProvider: PodcastRssProvider
        get() = networkFactory.podcastRssProvider

    val supabaseRealtimeBridge: SupabaseRealtimeBridge
        get() = networkFactory.supabaseRealtimeBridge

    private val playerFactory: CorePlayerFactory by lazy {
        CorePlayerFactory(
            context = appContext,
            streamUrlResolver = musicProvider,
            dispatchers = dispatchers,
            baseHttpClient = networkFactory.okHttpClient,
            preferencesRepository = preferencesRepository,
            onInvalidateStream = { trackId ->
                (playerFactory.playbackController as? com.auve.core.player.Media3PlaybackController)
                    ?.invalidateCachedStream(trackId)
            },
            onTrackPlaybackStarted = { track ->
                historyRepository.recordTrackPlayed(track, listenedSeconds = track.durationSeconds.toLong())
                runCatching { scrobbleClient.submitNowPlaying(track) }
            },
        )
    }

    val playbackController: PlaybackController
        get() = playerFactory.playbackController

    val equalizerController: EqualizerController
        get() = playerFactory.equalizerController

    val ambientAudioEngine: AmbientAudioEngine
        get() = playerFactory.ambientAudioEngine

    val videoController: AuveVideoController
        get() = playerFactory.videoController

    fun release() {
        supabaseRealtimeBridge.disconnect()
        playerFactory.release()
    }
}
