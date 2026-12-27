package com.auve.core.player

import android.content.Context
import com.auve.core.common.AuveDispatchers
import com.auve.core.model.Track
import com.auve.core.provider.StreamUrlResolver
import com.auve.core.repository.PreferencesRepository
import okhttp3.OkHttpClient

import com.auve.core.model.AudioStreamInfo

internal object AuveSharedHttpHolder {
    @Volatile
    var baseClient: OkHttpClient? = null
}

/**
 * Process-local bridge allowing Media3's [androidx.media3.datasource.ResolvingDataSource] inside
 * [AuveMediaService] to lazily resolve fresh stream URLs on ExoPlayer's worker thread without
 * dropping unresolved queue items or blocking the Main thread.
 */
fun interface LazyStreamResolver {
    suspend fun resolveFreshStream(mediaId: String): AudioStreamInfo?
}

internal object AuveStreamResolverBridge {
    @Volatile
    var resolver: LazyStreamResolver? = null

    @Volatile
    var invalidator: ((String) -> Unit)? = null
}

/**
 * Encapsulates Media3 audio, video, and equalizer engines for :app composition.
 */
class CorePlayerFactory(
    context: Context,
    streamUrlResolver: StreamUrlResolver,
    dispatchers: AuveDispatchers,
    private val baseHttpClient: OkHttpClient? = null,
    private val preferencesRepository: PreferencesRepository? = null,
    private val onInvalidateStream: (String) -> Unit = {},
    onTrackPlaybackStarted: suspend (Track) -> Unit,
) {
    private val appContext = context.applicationContext
    @Volatile
    private var videoCreated = false

    init {
        AuveSharedHttpHolder.baseClient = baseHttpClient
        AuveStreamResolverBridge.invalidator = onInvalidateStream
    }

    val playbackController: PlaybackController by lazy {
        Media3PlaybackController(
            context = appContext,
            streamUrlResolver = streamUrlResolver,
            dispatchers = dispatchers,
            preferencesRepository = preferencesRepository,
            onTrackPlaybackStarted = onTrackPlaybackStarted,
        )
    }

    val videoController: AuveVideoController by lazy {
        videoCreated = true
        AuveExoVideoController(
            context = appContext,
            dispatchers = dispatchers,
            baseHttpClient = baseHttpClient,
            onBeforeStartVideo = {
                playbackController.pause()
            },
        )
    }

    val equalizerController: EqualizerController
        get() = AuveEqualizerCoordinator

    val ambientAudioEngine: AmbientAudioEngine by lazy {
        AmbientAudioEngine()
    }

    fun release() {
        ambientAudioEngine.stop()
        if (videoCreated) videoController.release()
        (playbackController as? Media3PlaybackController)?.release()
    }
}
