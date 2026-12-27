package com.auve.core.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.auve.core.common.AuveDispatchers
import com.auve.core.model.MediaQualityOption
import com.auve.core.model.VideoCaptionTrack
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

data class ExoVideoUiState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isReconnecting: Boolean = false,
    val reconnectAttempt: Int = 0,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val volume: Float = 1f,
    val isMuted: Boolean = false,
    val selectedQualityLabel: String = "Auto",
    val selectedCaptionCode: String? = null,
    val availableTextLanguages: List<String> = emptyList(),
    val errorMessage: String? = null,
)

/**
 * Testable playback controller interface shared by AUVE VIDEO and AUVE LIVE ViewModels.
 */
interface AuveVideoController {
    val player: ExoPlayer?
    val state: StateFlow<ExoVideoUiState>

    fun loadStream(
        streamUrl: String,
        isLive: Boolean,
        resumePositionMs: Long = 0L,
        captions: List<VideoCaptionTrack> = emptyList(),
        qualityLabel: String = "Auto",
    )

    fun togglePlayPause()
    fun pause()
    fun seekTo(positionMs: Long)
    fun setPlaybackSpeed(speed: Float)
    fun setVolume(volume: Float)
    fun toggleMute()
    fun selectQuality(option: MediaQualityOption)
    fun selectCaptionLanguage(languageCode: String?)
    fun retry()
    fun stop()
    fun release()
}

/**
 * Shared Media3 ExoPlayer controller for native Video (VOD) and Live streams (HLS / DASH / MP4).
 * Automatically pauses music playback when active, restores watch position, supports speed,
 * captions, quality switches, and exponential-backoff live reconnects.
 */
@OptIn(UnstableApi::class)
class AuveExoVideoController(
    context: Context,
    dispatchers: AuveDispatchers,
    baseHttpClient: OkHttpClient? = null,
    private val onBeforeStartVideo: () -> Unit = {},
) : AuveVideoController {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.main)

    private val httpClient = (baseHttpClient?.newBuilder() ?: OkHttpClient.Builder())
        .cache(null)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    override val player: ExoPlayer = ExoPlayer.Builder(context.applicationContext)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                OkHttpDataSource.Factory(httpClient).setUserAgent("AUVE/1.0 (Android Video)"),
            ),
        )
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    private val _state = MutableStateFlow(ExoVideoUiState())
    override val state: StateFlow<ExoVideoUiState> = _state.asStateFlow()

    private var positionJob: Job? = null
    private var reconnectJob: Job? = null
    private var activeStreamUrl: String? = null
    private var activeIsLive: Boolean = false
    private var pendingSeekPositionMs: Long = 0L

    init {
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    _state.update { it.copy(isPlaying = isPlaying) }
                    if (isPlaying) startTicker() else stopTicker()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        reconnectJob?.cancel()
                        if (pendingSeekPositionMs > 0L && !activeIsLive) {
                            val target = pendingSeekPositionMs
                            pendingSeekPositionMs = 0L
                            player.seekTo(target)
                        }
                        _state.update {
                            it.copy(
                                isBuffering = false,
                                isReconnecting = false,
                                reconnectAttempt = 0,
                                durationMs = player.duration.takeIf { d -> d != C.TIME_UNSET && d > 0L } ?: 0L,
                                errorMessage = null,
                            )
                        }
                    } else if (playbackState == Player.STATE_BUFFERING) {
                        _state.update { it.copy(isBuffering = true) }
                    } else {
                        _state.update { it.copy(isBuffering = false) }
                    }
                }

                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                    val dur = player.duration.takeIf { d -> d != C.TIME_UNSET && d > 0L } ?: return
                    _state.update { it.copy(durationMs = dur) }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    _state.update {
                        it.copy(positionMs = player.currentPosition.coerceAtLeast(0L))
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val langs = tracks.groups
                        .filter { it.type == C.TRACK_TYPE_TEXT }
                        .flatMap { group ->
                            (0 until group.length).mapNotNull { idx ->
                                group.getTrackFormat(idx).language
                            }
                        }
                        .distinct()
                    _state.update { it.copy(availableTextLanguages = langs) }
                }

                override fun onPlayerError(error: PlaybackException) {
                    stopTicker()
                    if (activeIsLive && _state.value.reconnectAttempt < MAX_LIVE_RECONNECTS) {
                        scheduleLiveReconnect()
                    } else {
                        _state.update {
                            it.copy(
                                isBuffering = false,
                                isReconnecting = false,
                                errorMessage = error.localizedMessage ?: "Stream playback interrupted.",
                            )
                        }
                    }
                }
            },
        )
    }

    override fun loadStream(
        streamUrl: String,
        isLive: Boolean,
        resumePositionMs: Long,
        captions: List<VideoCaptionTrack>,
        qualityLabel: String,
    ) {
        onBeforeStartVideo()
        reconnectJob?.cancel()
        activeStreamUrl = streamUrl
        activeIsLive = isLive
        pendingSeekPositionMs = if (isLive) 0L else resumePositionMs.coerceAtLeast(0L)

        _state.update {
            it.copy(
                isBuffering = true,
                isReconnecting = false,
                reconnectAttempt = 0,
                positionMs = pendingSeekPositionMs,
                selectedQualityLabel = qualityLabel,
                errorMessage = null,
            )
        }

        val subtitleConfigs = captions.map { cap ->
            MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(cap.url))
                .setMimeType(
                    if (cap.url.endsWith(".srt", ignoreCase = true)) {
                        androidx.media3.common.MimeTypes.APPLICATION_SUBRIP
                    } else {
                        androidx.media3.common.MimeTypes.TEXT_VTT
                    },
                )
                .setLanguage(cap.languageCode)
                .setLabel(cap.label)
                .build()
        }

        val mediaItem = MediaItem.Builder()
            .setUri(streamUrl)
            .setSubtitleConfigurations(subtitleConfigs)
            .build()

        player.setMediaItem(mediaItem)
        player.prepare()
        player.playWhenReady = true
    }

    override fun togglePlayPause() {
        if (player.isPlaying) player.pause() else {
            onBeforeStartVideo()
            player.play()
        }
    }

    override fun pause() {
        player.pause()
    }

    override fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        _state.update { it.copy(positionMs = clamped) }
        player.seekTo(clamped)
    }

    override fun setPlaybackSpeed(speed: Float) {
        val safe = speed.coerceIn(0.5f, 2.0f)
        player.setPlaybackSpeed(safe)
        _state.update { it.copy(playbackSpeed = safe) }
    }

    override fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        player.volume = clamped
        _state.update { it.copy(volume = clamped, isMuted = clamped == 0f) }
    }

    override fun toggleMute() {
        val currentlyMuted = _state.value.isMuted
        val nextVolume = if (currentlyMuted) 1f else 0f
        player.volume = nextVolume
        _state.update { it.copy(isMuted = !currentlyMuted, volume = if (currentlyMuted) 1f else it.volume) }
    }

    override fun selectQuality(option: MediaQualityOption) {
        val resumeAt = if (activeIsLive) 0L else player.currentPosition.coerceAtLeast(0L)
        loadStream(
            streamUrl = option.streamUrl,
            isLive = activeIsLive,
            resumePositionMs = resumeAt,
            qualityLabel = option.label,
        )
    }

    override fun selectCaptionLanguage(languageCode: String?) {
        val paramsBuilder: TrackSelectionParameters.Builder = player.trackSelectionParameters.buildUpon()
        if (languageCode.isNullOrBlank()) {
            paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            paramsBuilder.setPreferredTextLanguage(languageCode)
        }
        player.trackSelectionParameters = paramsBuilder.build()
        _state.update { it.copy(selectedCaptionCode = languageCode) }
    }

    override fun retry() {
        val url = activeStreamUrl ?: return
        val resumeAt = if (activeIsLive) 0L else _state.value.positionMs
        loadStream(url, isLive = activeIsLive, resumePositionMs = resumeAt)
    }

    override fun stop() {
        reconnectJob?.cancel()
        stopTicker()
        player.stop()
        player.clearMediaItems()
        activeStreamUrl = null
    }

    override fun release() {
        stop()
        scope.cancel()
        player.release()
    }

    private fun scheduleLiveReconnect() {
        reconnectJob?.cancel()
        val nextAttempt = _state.value.reconnectAttempt + 1
        _state.update {
            it.copy(
                isReconnecting = true,
                reconnectAttempt = nextAttempt,
                errorMessage = null,
            )
        }
        reconnectJob = scope.launch {
            delay(nextAttempt * 2_000L)
            val url = activeStreamUrl ?: return@launch
            player.setMediaItem(MediaItem.fromUri(url))
            player.prepare()
            player.playWhenReady = true
        }
    }

    private fun startTicker() {
        positionJob?.cancel()
        positionJob = scope.launch {
            while (true) {
                _state.update {
                    it.copy(
                        positionMs = player.currentPosition.coerceAtLeast(0L),
                        durationMs = player.duration.takeIf { d -> d != C.TIME_UNSET && d > 0L } ?: it.durationMs,
                    )
                }
                delay(300L)
            }
        }
    }

    private fun stopTicker() {
        positionJob?.cancel()
    }

    companion object {
        private const val MAX_LIVE_RECONNECTS = 4
    }
}
