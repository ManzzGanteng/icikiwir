package com.auve.core.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * Persistent Media3 foreground service providing lock-screen, notification,
 * Bluetooth AVRCP, hardware audio-focus integration, CBR/VBR seeking, exponential
 * error retry, and lazy URI stream resolution for full-length AUVE audio streams.
 */
@OptIn(UnstableApi::class)
class AuveMediaService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null
    private var mediaCache: SimpleCache? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()

        // Dedicated uncached OkHttpClient for audio byte-range streaming (206 Partial Content).
        val streamingHttpClient = (AuveSharedHttpHolder.baseClient?.newBuilder() ?: OkHttpClient.Builder())
            .cache(null)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        val upstreamFactory = DefaultDataSource.Factory(
            this,
            OkHttpDataSource.Factory(streamingHttpClient)
                .setUserAgent("AUVE/2.0 (Android Media3)"),
        )

        // Bounded 128 MB Media3 SimpleCache for smooth seeking & re-buffer resilience (Metrolist pattern).
        val cache = runCatching {
            val cacheDir = File(cacheDir, "auve_media_cache").apply { mkdirs() }
            SimpleCache(
                cacheDir,
                LeastRecentlyUsedCacheEvictor(128L * 1024L * 1024L),
                StandaloneDatabaseProvider(this),
            )
        }.getOrNull()
        mediaCache = cache

        // Lazily resolves `auve://track/resolve?id=...` upstream of SimpleCache so cache keys
        // remain stable and HTTPS streams with contentLength use bounded HTTP Range chunking.
        val resolvingUpstreamFactory = DataSource.Factory {
            AuveResolvingUpstreamDataSource(
                streamingHttpClient = streamingHttpClient,
                fallbackDelegateFactory = upstreamFactory,
                lazyScheme = LAZY_SCHEME,
                lazyHost = LAZY_HOST,
                lazyQueryId = LAZY_QUERY_ID,
            )
        }

        val cachedDataSourceFactory = if (cache != null) {
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(resolvingUpstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } else {
            resolvingUpstreamFactory
        }

        // Enable constant-bitrate seeking for local/remote MP3 & AAC streams lacking Xing/VBRI tables.
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)

        val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(3) {
            override fun getRetryDelayMsFor(
                loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
            ): Long = if (loadErrorInfo.errorCount <= 3) {
                1_000L * (1 shl (loadErrorInfo.errorCount - 1))
            } else {
                C.TIME_UNSET
            }
        }

        val mediaSourceFactory = DefaultMediaSourceFactory(cachedDataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(loadErrorPolicy)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 2_000,
                /* bufferForPlaybackAfterRebufferMs = */ 4_000,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.addListener(
            object : Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    AuveEqualizerCoordinator.attachToSession(audioSessionId)
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.e(
                        "AuveMediaService",
                        "ExoPlayer error (${error.errorCodeName}): ${error.message}",
                        error,
                    )
                }
            },
        )
        AuveEqualizerCoordinator.attachToSession(player.audioSessionId)

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent().apply { setPackage(packageName) }
        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        exoPlayer = player
        mediaSession = MediaSession.Builder(this, player)
            .setId(PlayerEngineDefaults.MEDIA_SESSION_TAG)
            .setSessionActivity(sessionActivityPendingIntent)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null ||
            !player.playWhenReady ||
            player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        AuveEqualizerCoordinator.release()
        mediaSession?.run {
            player.release()
            release()
        }
        runCatching { mediaCache?.release() }
        mediaCache = null
        mediaSession = null
        exoPlayer = null
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(PlayerEngineDefaults.NOTIFICATION_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    PlayerEngineDefaults.NOTIFICATION_CHANNEL_ID,
                    "AUVE Audio Playback",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Controls for active music streaming"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    companion object {
        const val LAZY_SCHEME = "auve"
        const val LAZY_HOST = "track"
        const val LAZY_PATH = "resolve"
        const val LAZY_QUERY_ID = "id"

        fun buildLazyTrackUri(trackId: String): Uri = Uri.Builder()
            .scheme(LAZY_SCHEME)
            .authority(LAZY_HOST)
            .appendPath(LAZY_PATH)
            .appendQueryParameter(LAZY_QUERY_ID, trackId)
            .build()
    }
}
