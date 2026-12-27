package com.auve.core.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.auve.core.common.AppResult
import com.auve.core.common.AuveDispatchers
import com.auve.core.model.AudioStreamInfo
import com.auve.core.model.PlaybackState
import com.auve.core.model.PlaybackStatus
import com.auve.core.model.RepeatMode
import com.auve.core.model.SavedPlaybackSnapshot
import com.auve.core.model.Track
import com.auve.core.provider.MusicProvider
import com.auve.core.provider.StreamUrlResolver
import com.auve.core.repository.PreferencesRepository
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Production Media3 playback controller syncing ExoPlayer / MediaSessionService
 * with AUVE's reactive [PlaybackState], 1:1 queue alignment with lazy stream resolution,
 * MIME-type preservation, sleep timer, cold-start queue restoration, and exact-recording
 * cross-provider fallback.
 */
class Media3PlaybackController(
    context: Context,
    private val streamUrlResolver: StreamUrlResolver,
    private val dispatchers: AuveDispatchers,
    private val fallbackProvider: MusicProvider? = streamUrlResolver as? MusicProvider,
    private val preferencesRepository: PreferencesRepository? = null,
    private val onTrackPlaybackStarted: suspend (Track) -> Unit = {},
) : PlaybackController {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.main)

    private val _playbackState = MutableStateFlow(PlaybackState())
    override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var pendingCommand: ((MediaController) -> Unit)? = null

    private var positionTickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var sleepFinishCurrentTrack: Boolean = false
    private var sleepFadeActive: Boolean = false
    private var resolveJob: Job? = null

    @Volatile
    private var activeQueue: List<Track> = emptyList()
    private val resolvedStreamsCache = ConcurrentHashMap<String, AudioStreamInfo>()
    private var lastReportedTrackId: String? = null
    private val fallbackAttemptedIds = mutableSetOf<String>()

    init {
        AuveStreamResolverBridge.resolver = LazyStreamResolver { trackId ->
            resolveFreshForBridge(trackId)
        }
    }

    override fun prepare() {
        ensureConnected()
    }

    @Synchronized
    private fun ensureConnected() {
        if (controllerFuture != null) return
        val token = SessionToken(
            appContext,
            ComponentName(appContext, AuveMediaService::class.java),
        )
        val future = MediaController.Builder(appContext, token).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                runCatching { future.get() }.onSuccess { controller ->
                    mediaController = controller
                    attachControllerListener(controller)
                    syncFromPlayer(controller)
                    if (activeQueue.isEmpty() && controller.mediaItemCount == 0 && pendingCommand == null) {
                        restoreSavedQueueIfNeeded(controller)
                    }
                    pendingCommand?.invoke(controller)
                    pendingCommand = null
                }.onFailure { error ->
                    _playbackState.update {
                        it.copy(
                            status = PlaybackStatus.ERROR,
                            errorMessage = error.message ?: "Unable to initialize Media3 session.",
                        )
                    }
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    private fun attachControllerListener(controller: MediaController) {
        controller.addListener(
            object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    val relevant = events.containsAny(
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_MEDIA_METADATA_CHANGED,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                        Player.EVENT_REPEAT_MODE_CHANGED,
                    )
                    if (relevant) {
                        syncFromPlayer(controller)
                    }

                    if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
                        if (controller.isPlaying) startPositionTicker() else stopPositionTicker()
                    }
                    if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                        if (controller.playbackState == Player.STATE_ENDED && sleepFinishCurrentTrack) {
                            completeSleepTimerAndResetVolume(controller)
                        }
                        if (controller.playbackState == Player.STATE_ENDED ||
                            controller.playbackState == Player.STATE_IDLE
                        ) {
                            stopPositionTicker()
                        }
                        if (controller.playbackState == Player.STATE_READY && controller.isPlaying) {
                            val current = currentTrackFrom(controller)
                            val exoDurSec = controller.duration
                                .takeIf { it != C.TIME_UNSET && it > 0L }
                                ?.let { (it / 1_000L).toInt() }
                            val hydrated = if (current != null && current.durationSeconds <= 0 && exoDurSec != null) {
                                current.copy(durationSeconds = exoDurSec)
                            } else {
                                current
                            }
                            reportStartedIfNeeded(hydrated)
                        }
                    }
                    if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                        if (sleepFinishCurrentTrack) {
                            completeSleepTimerAndResetVolume(controller)
                        }
                        _playbackState.update { it.copy(audioCodecLabel = null) }
                        reportStartedIfNeeded(currentTrackFrom(controller))
                        persistCurrentSnapshot()
                    }
                    if (events.contains(Player.EVENT_IS_PLAYING_CHANGED) && !controller.isPlaying) {
                        persistCurrentSnapshot()
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val codecLabel = extractAudioCodecLabel(tracks)
                    if (codecLabel != null) {
                        _playbackState.update { it.copy(audioCodecLabel = codecLabel) }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    stopPositionTicker()
                    val failingTrack = currentTrackFrom(controller)
                    if (failingTrack != null && fallbackAttemptedIds.add(failingTrack.id)) {
                        resolveJob?.cancel()
                        resolveJob = scope.launch {
                            val recovered = tryResolveAuthorizedFallback(failingTrack)
                            if (recovered != null) {
                                val (altTrack, streamInfo) = recovered
                                val idx = activeQueue.indexOfFirst { it.id == failingTrack.id }
                                val finalTrack = altTrack.copy(
                                    streamUrl = streamInfo.streamUrl,
                                    isPreviewOnly = streamInfo.isPreviewOnly,
                                )
                                resolvedStreamsCache[finalTrack.id] = streamInfo
                                if (idx >= 0) {
                                    activeQueue = activeQueue.toMutableList().apply { set(idx, finalTrack) }
                                }
                                _playbackState.update { cur ->
                                    cur.copy(
                                        currentTrack = finalTrack,
                                        queue = activeQueue,
                                        status = PlaybackStatus.BUFFERING,
                                        errorMessage = null,
                                        fallbackNotice = "Switched to source: ${altTrack.attribution.providerName}",
                                    )
                                }
                                withController { c ->
                                    val cIdx = c.currentMediaItemIndex
                                    val item = finalTrack.toMediaItem(streamInfo)
                                    if (cIdx in 0 until c.mediaItemCount) {
                                        c.replaceMediaItem(cIdx, item)
                                    } else {
                                        c.setMediaItem(item)
                                    }
                                    c.prepare()
                                    c.play()
                                }
                                return@launch
                            }
                            _playbackState.update {
                                it.copy(
                                    status = PlaybackStatus.ERROR,
                                    errorMessage = error.localizedMessage ?: "Stream playback failed.",
                                )
                            }
                        }
                        return
                    }
                    _playbackState.update {
                        it.copy(
                            status = PlaybackStatus.ERROR,
                            errorMessage = error.localizedMessage ?: "Stream playback failed.",
                        )
                    }
                }
            },
        )
    }

    private fun reportStartedIfNeeded(current: Track?) {
        if (current != null && current.id != lastReportedTrackId) {
            lastReportedTrackId = current.id
            scope.launch { onTrackPlaybackStarted(current) }
        }
    }

    override fun playTrack(track: Track, queue: List<Track>) {
        val safeQueue = if (queue.any { it.id == track.id }) queue else listOf(track) + queue
        val index = safeQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        playQueue(safeQueue, index)
    }

    override fun playQueue(tracks: List<Track>, startIndex: Int) {
        if (tracks.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, tracks.lastIndex)
        val initialTrack = tracks[safeIndex]

        resolveJob?.cancel()
        fallbackAttemptedIds.clear()
        activeQueue = tracks
        lastReportedTrackId = null

        _playbackState.update {
            it.copy(
                currentTrack = initialTrack,
                queue = tracks,
                currentIndex = safeIndex,
                status = PlaybackStatus.BUFFERING,
                positionMs = 0L,
                durationMs = initialTrack.durationSeconds.takeIf { d -> d > 0 }?.times(1_000L) ?: 0L,
                audioCodecLabel = null,
                errorMessage = null,
                fallbackNotice = null,
            )
        }

        resolveJob = scope.launch {
            var resolvedTrack = initialTrack
            var resolvedStream: AudioStreamInfo? = null
            var notice: String? = null
            var resolutionErrorMsg: String? = null

            when (val resolved = streamUrlResolver.resolveStream(initialTrack)) {
                is AppResult.Success -> {
                    resolvedStream = resolved.data
                    resolvedStreamsCache[initialTrack.id] = resolved.data
                }
                is AppResult.Failure -> {
                    resolutionErrorMsg = resolved.error.message
                    fallbackAttemptedIds.add(initialTrack.id)
                    val fallbackPair = tryResolveAuthorizedFallback(initialTrack)
                    if (fallbackPair != null) {
                        resolvedTrack = fallbackPair.first
                        resolvedStream = fallbackPair.second
                        resolvedStreamsCache[resolvedTrack.id] = fallbackPair.second
                        notice = "Switched to source: ${resolvedTrack.attribution.providerName}"
                    }
                }
            }

            if (resolvedStream == null) {
                _playbackState.update {
                    it.copy(
                        status = PlaybackStatus.ERROR,
                        errorMessage = resolutionErrorMsg
                            ?: "No playable stream found for ${initialTrack.title}.",
                    )
                }
                return@launch
            }

            val updatedCurrent = resolvedTrack.copy(
                streamUrl = resolvedStream.streamUrl,
                isPreviewOnly = resolvedStream.isPreviewOnly,
            )
            val updatedTracks = tracks.mapIndexed { idx, item ->
                if (idx == safeIndex) updatedCurrent else item
            }
            activeQueue = updatedTracks
            _playbackState.update {
                it.copy(
                    currentTrack = updatedCurrent,
                    queue = updatedTracks,
                    fallbackNotice = notice,
                )
            }

            // Build 1:1 MediaItems across the entire queue without dropping unresolved items.
            // Unresolved/dynamic queue entries use `auve://track/resolve?id=...` via ResolvingDataSource.
            val mediaItems = updatedTracks.mapIndexed { idx, item ->
                if (idx == safeIndex) {
                    item.toMediaItem(resolvedStream)
                } else {
                    val cachedInfo = resolvedStreamsCache[item.id]
                    if (cachedInfo != null && !item.id.startsWith("local|")) {
                        item.toMediaItem(cachedInfo)
                    } else {
                        item.toLazyMediaItem()
                    }
                }
            }

            withController { controller ->
                controller.setMediaItems(mediaItems, safeIndex, 0L)
                controller.prepare()
                controller.play()
                persistCurrentSnapshot()
            }
        }
    }

    private suspend fun resolveFreshForBridge(trackId: String): AudioStreamInfo? {
        val track = activeQueue.firstOrNull { it.id == trackId } ?: return null
        if (!track.id.startsWith("local|")) {
            resolvedStreamsCache[trackId]?.let { return it }
        }
        return when (val res = streamUrlResolver.resolveStream(track)) {
            is AppResult.Success -> {
                val info = res.data
                resolvedStreamsCache[trackId] = info
                scope.launch {
                    val updated = activeQueue.map { item ->
                        if (item.id == trackId) {
                            item.copy(
                                streamUrl = info.streamUrl,
                                isPreviewOnly = info.isPreviewOnly,
                            )
                        } else {
                            item
                        }
                    }
                    activeQueue = updated
                    _playbackState.update { state ->
                        val curTrack = state.currentTrack
                        state.copy(
                            queue = updated,
                            currentTrack = if (curTrack?.id == trackId) {
                                curTrack.copy(
                                    streamUrl = info.streamUrl,
                                    isPreviewOnly = info.isPreviewOnly,
                                )
                            } else {
                                curTrack
                            },
                        )
                    }
                }
                info
            }
            is AppResult.Failure -> {
                val fallback = tryResolveAuthorizedFallback(track) ?: return null
                resolvedStreamsCache[track.id] = fallback.second
                fallback.second
            }
        }
    }

    private suspend fun tryResolveAuthorizedFallback(failingTrack: Track): Pair<Track, AudioStreamInfo>? {
        val provider = fallbackProvider ?: return null
        val alternatives = provider.findExactPlaybackAlternatives(failingTrack)
        for (candidate in alternatives) {
            if (!failingTrack.isPreviewOnly && candidate.isPreviewOnly) continue
            when (val res = streamUrlResolver.resolveStream(candidate)) {
                is AppResult.Success -> {
                    if (!failingTrack.isPreviewOnly && res.data.isPreviewOnly) continue
                    return candidate to res.data
                }
                is AppResult.Failure -> continue
            }
        }
        return null
    }

    override fun togglePlayPause() {
        withController { controller ->
            if (controller.isPlaying) {
                controller.pause()
            } else {
                if (controller.playbackState == Player.STATE_ENDED) {
                    controller.seekTo(0L)
                }
                controller.play()
            }
        }
    }

    override fun play() {
        withController { it.play() }
    }

    override fun pause() {
        withController { it.pause() }
    }

    override fun seekTo(positionMs: Long) {
        val currentDur = _playbackState.value.durationMs
        val clamped = if (currentDur > 0L) {
            positionMs.coerceIn(0L, currentDur)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        _playbackState.update { it.copy(positionMs = clamped) }
        withController { it.seekTo(clamped) }
    }

    override fun skipNext() {
        withController { controller ->
            if (controller.hasNextMediaItem()) {
                controller.seekToNextMediaItem()
                controller.play()
            } else if (_playbackState.value.repeatMode == RepeatMode.ALL && activeQueue.isNotEmpty()) {
                controller.seekTo(0, 0L)
                controller.play()
            }
        }
    }

    override fun skipPrevious() {
        withController { controller ->
            if (controller.currentPosition > 3_500L) {
                controller.seekTo(0L)
            } else if (controller.hasPreviousMediaItem()) {
                controller.seekToPreviousMediaItem()
                controller.play()
            } else {
                controller.seekTo(0L)
            }
        }
    }

    override fun toggleShuffle() {
        withController { controller ->
            controller.shuffleModeEnabled = !controller.shuffleModeEnabled
            persistCurrentSnapshot()
        }
    }

    override fun cycleRepeatMode() {
        val next = when (_playbackState.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        setRepeatMode(next)
    }

    override fun setRepeatMode(mode: RepeatMode) {
        val media3Mode = when (mode) {
            RepeatMode.OFF -> Player.REPEAT_MODE_OFF
            RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            RepeatMode.ONE -> Player.REPEAT_MODE_ONE
        }
        withController {
            it.repeatMode = media3Mode
            persistCurrentSnapshot()
        }
    }

    override fun addToQueue(track: Track) {
        if (activeQueue.isEmpty()) {
            playTrack(track)
            return
        }
        activeQueue = activeQueue + track
        _playbackState.update { it.copy(queue = activeQueue) }
        val cachedInfo = resolvedStreamsCache[track.id]
        val mediaItem = if (cachedInfo != null && !track.id.startsWith("local|")) {
            track.toMediaItem(cachedInfo)
        } else {
            track.toLazyMediaItem()
        }
        withController { it.addMediaItem(mediaItem) }
    }

    override fun removeFromQueue(index: Int) {
        if (index !in activeQueue.indices) return
        val targetId = activeQueue[index].id
        activeQueue = activeQueue.toMutableList().apply { removeAt(index) }
        _playbackState.update { state ->
            val newIdx = state.currentTrack?.let { cur ->
                activeQueue.indexOfFirst { it.id == cur.id }
            } ?: -1
            state.copy(queue = activeQueue, currentIndex = newIdx)
        }
        withController { controller ->
            for (i in 0 until controller.mediaItemCount) {
                if (controller.getMediaItemAt(i).mediaId == targetId) {
                    controller.removeMediaItem(i)
                    break
                }
            }
        }
    }

    override fun setSleepTimer(durationMinutes: Int) {
        setSleepTimer(durationMinutes = durationMinutes, finishCurrentTrack = false)
    }

    override fun setSleepTimer(durationMinutes: Int, finishCurrentTrack: Boolean) {
        sleepTimerJob?.cancel()
        sleepFinishCurrentTrack = false
        restoreVolumeAfterSleepFade()
        if (durationMinutes <= 0) {
            _playbackState.update {
                it.copy(sleepTimerRemainingMs = null, finishCurrentTrackOnSleep = false)
            }
            return
        }
        var remainingMs = durationMinutes * 60_000L
        _playbackState.update {
            it.copy(
                sleepTimerRemainingMs = remainingMs,
                finishCurrentTrackOnSleep = finishCurrentTrack,
            )
        }
        val fadeWindowMs = 10_000L
        sleepTimerJob = scope.launch {
            while (remainingMs > 0L) {
                delay(500L)
                remainingMs = (remainingMs - 500L).coerceAtLeast(0L)
                _playbackState.update { it.copy(sleepTimerRemainingMs = remainingMs) }
                if (!finishCurrentTrack && remainingMs in 1L..fadeWindowMs) {
                    val baseVol = if (_playbackState.value.isAudioDucked) 0.25f else 1.0f
                    val targetVol = (remainingMs.toFloat() / fadeWindowMs.toFloat()).coerceIn(0f, 1f) * baseVol
                    sleepFadeActive = true
                    mediaController?.volume = targetVol
                }
            }
            val controller = mediaController
            if (finishCurrentTrack && controller != null && controller.isPlaying) {
                // Wait for the current track to finish, fading smoothly in its final 10 seconds.
                sleepFinishCurrentTrack = true
                _playbackState.update { it.copy(sleepTimerRemainingMs = 0L, finishCurrentTrackOnSleep = true) }
                while (sleepFinishCurrentTrack && controller.isPlaying) {
                    val dur = controller.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
                    val remTrack = if (dur > 0L) (dur - controller.currentPosition).coerceAtLeast(0L) else Long.MAX_VALUE
                    if (remTrack in 1L..fadeWindowMs) {
                        val baseVol = if (_playbackState.value.isAudioDucked) 0.25f else 1.0f
                        val targetVol = (remTrack.toFloat() / fadeWindowMs.toFloat()).coerceIn(0f, 1f) * baseVol
                        sleepFadeActive = true
                        controller.volume = targetVol
                    }
                    delay(400L)
                }
                if (sleepFinishCurrentTrack) {
                    completeSleepTimerAndResetVolume(controller)
                }
            } else {
                pause()
                restoreVolumeAfterSleepFade()
                _playbackState.update {
                    it.copy(sleepTimerRemainingMs = null, finishCurrentTrackOnSleep = false)
                }
            }
        }
    }

    override fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepFinishCurrentTrack = false
        restoreVolumeAfterSleepFade()
        _playbackState.update {
            it.copy(sleepTimerRemainingMs = null, finishCurrentTrackOnSleep = false)
        }
    }

    private fun completeSleepTimerAndResetVolume(controller: MediaController) {
        sleepFinishCurrentTrack = false
        sleepTimerJob?.cancel()
        controller.pause()
        restoreVolumeAfterSleepFade()
        _playbackState.update {
            it.copy(sleepTimerRemainingMs = null, finishCurrentTrackOnSleep = false)
        }
    }

    private fun restoreVolumeAfterSleepFade() {
        if (sleepFadeActive) {
            sleepFadeActive = false
            val baseVol = if (_playbackState.value.isAudioDucked) 0.25f else 1.0f
            mediaController?.volume = baseVol
        }
    }

    override fun clearError() {
        _playbackState.update { it.copy(errorMessage = null) }
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        _playbackState.update { it.copy(playbackSpeed = clamped) }
        withController { controller ->
            controller.setPlaybackSpeed(clamped)
        }
    }

    override fun applyAudioDucking(ducked: Boolean) {
        _playbackState.update { it.copy(isAudioDucked = ducked) }
        withController { controller ->
            controller.volume = if (ducked) 0.25f else 1.0f
        }
    }

    override fun syncToPartyTimestamp(targetPositionMs: Long, isPlaying: Boolean) {
        val safeTarget = targetPositionMs.coerceAtLeast(0L)
        withController { controller ->
            val currentPos = controller.currentPosition.coerceAtLeast(0L)
            // ±250ms deadband prevents audible micro-seeks during Listen Together / Watch Party.
            if (abs(currentPos - safeTarget) > 250L) {
                controller.seekTo(safeTarget)
                _playbackState.update { it.copy(positionMs = safeTarget) }
            }
            if (isPlaying && !controller.isPlaying) {
                controller.play()
            } else if (!isPlaying && controller.isPlaying) {
                controller.pause()
            }
        }
    }

    private fun withController(action: (MediaController) -> Unit) {
        val current = mediaController
        if (current != null) {
            action(current)
        } else {
            pendingCommand = action
            ensureConnected()
        }
    }

    private fun startPositionTicker() {
        positionTickerJob?.cancel()
        positionTickerJob = scope.launch {
            while (true) {
                mediaController?.let { syncFromPlayer(it) }
                delay(250L)
            }
        }
    }

    private fun stopPositionTicker() {
        positionTickerJob?.cancel()
    }

    private fun syncFromPlayer(controller: MediaController) {
        val currentTrack = currentTrackFrom(controller)
        val status = when {
            controller.playerError != null -> PlaybackStatus.ERROR
            controller.playbackState == Player.STATE_BUFFERING -> PlaybackStatus.BUFFERING
            controller.isPlaying -> PlaybackStatus.PLAYING
            controller.playbackState == Player.STATE_ENDED -> PlaybackStatus.ENDED
            controller.playbackState == Player.STATE_READY -> PlaybackStatus.PAUSED
            else -> if (currentTrack != null) PlaybackStatus.PAUSED else PlaybackStatus.IDLE
        }

        val exoDurationMs = controller.duration.takeIf { it != C.TIME_UNSET && it > 0L }
        val metaDurationMs = currentTrack?.durationSeconds?.takeIf { it > 0 }?.times(1_000L)
        val duration = exoDurationMs ?: metaDurationMs ?: 0L

        val pos = controller.currentPosition.coerceAtLeast(0L).let { rawPos ->
            if (duration > 0L) rawPos.coerceAtMost(duration) else rawPos
        }

        val repeat = when (controller.repeatMode) {
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            else -> RepeatMode.OFF
        }
        val index = currentTrack?.let { cur ->
            activeQueue.indexOfFirst { it.id == cur.id }
        } ?: controller.currentMediaItemIndex.takeIf { it in activeQueue.indices } ?: -1

        _playbackState.update { prev ->
            prev.copy(
                currentTrack = currentTrack ?: prev.currentTrack,
                queue = activeQueue,
                currentIndex = if (index >= 0) index else prev.currentIndex,
                status = if (activeQueue.isEmpty() && prev.currentTrack == null) {
                    PlaybackStatus.IDLE
                } else {
                    status
                },
                positionMs = pos,
                durationMs = duration,
                shuffleEnabled = controller.shuffleModeEnabled,
                repeatMode = repeat,
            )
        }
    }

    private fun currentTrackFrom(controller: MediaController): Track? {
        val id = controller.currentMediaItem?.mediaId
        if (id != null) {
            activeQueue.firstOrNull { it.id == id }?.let { return it }
        }
        return activeQueue.getOrNull(controller.currentMediaItemIndex)
    }

    private fun Track.toMediaItem(streamInfo: AudioStreamInfo): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artistName)
            .setAlbumTitle(albumName)
            .apply {
                artwork.preferredLarge?.let { setArtworkUri(Uri.parse(it)) }
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(streamInfo.streamUrl)
            .setMediaMetadata(meta)
            .apply {
                when {
                    streamInfo.isHls -> setMimeType(MimeTypes.APPLICATION_M3U8)
                    !streamInfo.mimeType.isNullOrBlank() -> setMimeType(streamInfo.mimeType)
                }
            }
            .build()
    }

    private fun Track.toLazyMediaItem(): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artistName)
            .setAlbumTitle(albumName)
            .apply {
                artwork.preferredLarge?.let { setArtworkUri(Uri.parse(it)) }
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(AuveMediaService.buildLazyTrackUri(id))
            .setMediaMetadata(meta)
            .build()
    }

    private fun extractAudioCodecLabel(tracks: Tracks): String? {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO || !group.isSelected) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                val format = group.getTrackFormat(i)
                val mime = format.sampleMimeType.orEmpty().lowercase()
                val codecs = format.codecs.orEmpty().lowercase()
                val codecName = when {
                    mime.contains("opus") || codecs.contains("opus") -> "Opus"
                    mime.contains("flac") -> "FLAC"
                    mime.contains("vorbis") -> "Vorbis"
                    mime.contains("mpeg") -> "MP3"
                    mime.contains("mp4a") || codecs.contains("mp4a") || mime.contains("aac") -> "AAC"
                    mime.contains("raw") -> "PCM"
                    else -> mime.substringAfter('/').uppercase().takeIf { it.isNotEmpty() } ?: "Audio"
                }
                val rawBitrate = format.bitrate.takeIf { it > 0 } ?: format.averageBitrate.takeIf { it > 0 }
                return if (rawBitrate != null) {
                    "$codecName · ${rawBitrate / 1000} kbps"
                } else if (codecName == "FLAC" || codecName == "PCM") {
                    "$codecName · Lossless"
                } else {
                    codecName
                }
            }
        }
        return null
    }

    private fun restoreSavedQueueIfNeeded(controller: MediaController) {
        val repo = preferencesRepository ?: return
        scope.launch {
            val saved = runCatching { repo.savedPlaybackSnapshot.first() }.getOrNull() ?: return@launch
            if (saved.tracks.isEmpty() || activeQueue.isNotEmpty() || controller.mediaItemCount > 0) {
                return@launch
            }
            val safeIdx = saved.currentIndex.coerceIn(0, saved.tracks.lastIndex)
            val current = saved.tracks[safeIdx]
            activeQueue = saved.tracks
            val mediaItems = saved.tracks.map { it.toLazyMediaItem() }
            controller.shuffleModeEnabled = saved.shuffleEnabled
            controller.repeatMode = when (saved.repeatMode) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                RepeatMode.ONE -> Player.REPEAT_MODE_ONE
            }
            controller.setMediaItems(mediaItems, safeIdx, saved.positionMs.coerceAtLeast(0L))
            controller.prepare()
            _playbackState.update {
                it.copy(
                    currentTrack = current,
                    queue = saved.tracks,
                    currentIndex = safeIdx,
                    status = PlaybackStatus.PAUSED,
                    positionMs = saved.positionMs.coerceAtLeast(0L),
                    durationMs = current.durationSeconds.takeIf { d -> d > 0 }?.times(1_000L) ?: 0L,
                    shuffleEnabled = saved.shuffleEnabled,
                    repeatMode = saved.repeatMode,
                )
            }
        }
    }

    private fun persistCurrentSnapshot() {
        val repo = preferencesRepository ?: return
        val queue = activeQueue
        if (queue.isEmpty()) return
        val state = _playbackState.value
        val pos = mediaController?.currentPosition?.coerceAtLeast(0L) ?: state.positionMs
        val idx = state.currentIndex.coerceIn(0, queue.lastIndex)
        val snapshot = SavedPlaybackSnapshot(
            tracks = queue.take(100),
            currentIndex = idx,
            positionMs = pos,
            shuffleEnabled = state.shuffleEnabled,
            repeatMode = state.repeatMode,
        )
        CoroutineScope(SupervisorJob() + dispatchers.io).launch {
            runCatching { repo.savePlaybackSnapshot(snapshot) }
        }
    }

    fun invalidateCachedStream(trackId: String) {
        resolvedStreamsCache.remove(trackId)
    }

    fun release() {
        persistCurrentSnapshot()
        positionTickerJob?.cancel()
        sleepTimerJob?.cancel()
        resolveJob?.cancel()
        scope.cancel()
        AuveStreamResolverBridge.resolver = null
        AuveStreamResolverBridge.invalidator = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
    }
}
