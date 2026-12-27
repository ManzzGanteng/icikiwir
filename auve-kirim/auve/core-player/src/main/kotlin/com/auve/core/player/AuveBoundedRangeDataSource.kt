package com.auve.core.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import com.auve.core.model.AudioStreamInfo
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Pure chunk-size calculation adapted from Metrolist's `directMediaChunkSize` (GPL-3.0).
 * Keeps each HTTP byte-range read bounded to avoid open-ended `googlevideo.com` throttling
 * while minimizing round-trips for long full-duration tracks.
 */
object AuveBoundedRangeMath {
    const val DEFAULT_MAX_AUDIO_CHUNK_BYTES: Long = 1_048_576L // 1 MiB
    const val DEFAULT_FALLBACK_CHUNK_BYTES: Long = 512L * 1_024L // 512 KiB
    private const val AUDIO_SECONDS_PER_RANGE: Long = 60L

    fun computeAudioChunkSize(
        contentLengthBytes: Long,
        rangeChunkSizeBytes: Long,
        bitrate: Int?,
        durationSeconds: Int? = null,
    ): Int {
        val requestedLimit = rangeChunkSizeBytes
            .takeIf { it > 0L }
            ?: DEFAULT_MAX_AUDIO_CHUNK_BYTES
        val cappedLimit = requestedLimit.coerceIn(1L, DEFAULT_MAX_AUDIO_CHUNK_BYTES)
        val bytesPerSecond = bitrate?.takeIf { it > 0 }?.let { it.toLong() / 8L }
            ?: if (contentLengthBytes > 0L && durationSeconds != null && durationSeconds > 0) {
                contentLengthBytes / durationSeconds.toLong()
            } else {
                null
            }
        val byDuration = bytesPerSecond
            ?.coerceIn(1L, Int.MAX_VALUE / AUDIO_SECONDS_PER_RANGE)
            ?.times(AUDIO_SECONDS_PER_RANGE)
            ?: DEFAULT_FALLBACK_CHUNK_BYTES
        return minOf(cappedLimit, byDuration).coerceAtLeast(16_384L).toInt()
    }
}

/**
 * Bounded HTTP `Range: bytes=start-end` Media3 [DataSource] adapted from Metrolist's
 * full-duration playback pattern (GPL-3.0). Handles arbitrary seeking across the full
 * track length and triggers [onStreamExpired] on HTTP 403/410 so retries fetch a fresh URL.
 */
@OptIn(UnstableApi::class)
internal class AuveBoundedRangeDataSource(
    private val httpClient: OkHttpClient,
    private val streamInfo: AudioStreamInfo,
    private val onStreamExpired: (() -> Unit)? = null,
) : BaseDataSource(/* isNetwork = */ true) {

    private var opened = false
    private var currentUri: Uri = Uri.EMPTY
    private var readPosition = 0L
    private var endPositionExclusive = 0L
    private var currentResponse: Response? = null
    private var currentStream: InputStream? = null
    private var chunkRemaining = 0L

    private val totalSize: Long = streamInfo.contentLengthBytes ?: C.LENGTH_UNSET.toLong()
    private val chunkSize: Int = AuveBoundedRangeMath.computeAudioChunkSize(
        contentLengthBytes = totalSize.coerceAtLeast(0L),
        rangeChunkSizeBytes = streamInfo.rangeChunkSizeBytes,
        bitrate = streamInfo.bitrate,
    )

    override fun open(dataSpec: DataSpec): Long {
        if (totalSize <= 0L) throw IOException("Bounded range requires positive contentLengthBytes")
        currentUri = dataSpec.uri
        transferInitializing(dataSpec)

        readPosition = dataSpec.position.coerceAtLeast(0L)
        if (readPosition >= totalSize) {
            opened = true
            transferStarted(dataSpec)
            return 0L
        }
        val requestedLen = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, totalSize - readPosition)
        } else {
            totalSize - readPosition
        }
        endPositionExclusive = readPosition + requestedLen
        opened = true
        transferStarted(dataSpec)
        return requestedLen
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (readPosition >= endPositionExclusive) return C.RESULT_END_OF_INPUT

        if (currentStream == null || chunkRemaining <= 0L) {
            openNextChunk()
        }
        val stream = currentStream ?: return C.RESULT_END_OF_INPUT
        val maxRead = minOf(
            length.toLong(),
            chunkRemaining,
            endPositionExclusive - readPosition,
        ).toInt()
        val bytesRead = stream.read(buffer, offset, maxRead)
        if (bytesRead == -1) {
            closeCurrentChunk()
            if (readPosition >= endPositionExclusive) return C.RESULT_END_OF_INPUT
            openNextChunk()
            val retryStream = currentStream ?: return C.RESULT_END_OF_INPUT
            val retryRead = retryStream.read(buffer, offset, maxRead)
            if (retryRead <= 0) return C.RESULT_END_OF_INPUT
            consume(retryRead)
            return retryRead
        }
        consume(bytesRead)
        return bytesRead
    }

    private fun consume(count: Int) {
        readPosition += count
        chunkRemaining -= count
        bytesTransferred(count)
    }

    private fun openNextChunk() {
        closeCurrentChunk()
        val chunkEndInclusive = minOf(
            readPosition + chunkSize.toLong() - 1L,
            endPositionExclusive - 1L,
        )
        if (chunkEndInclusive < readPosition) return

        val reqBuilder = Request.Builder()
            .url(streamInfo.streamUrl)
            .header("Range", "bytes=$readPosition-$chunkEndInclusive")
            .get()
        streamInfo.requestHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank() && !k.equals("Range", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }

        val response = httpClient.newCall(reqBuilder.build()).execute()
        if (response.code == 403 || response.code == 410) {
            response.close()
            onStreamExpired?.invoke()
            throw IOException("Stream URL expired (HTTP ${response.code})")
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw IOException("Bounded range HTTP $code")
        }
        val body = response.body ?: run {
            response.close()
            throw IOException("Empty bounded range response body")
        }
        currentResponse = response
        currentStream = body.byteStream()
        chunkRemaining = (chunkEndInclusive - readPosition + 1L)
    }

    private fun closeCurrentChunk() {
        runCatching { currentStream?.close() }
        runCatching { currentResponse?.close() }
        currentStream = null
        currentResponse = null
        chunkRemaining = 0L
    }

    override fun close() {
        closeCurrentChunk()
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    override fun getUri(): Uri = currentUri
}

/**
 * Upstream [DataSource] resolving `auve://track/resolve?id=...` lazily inside
 * [androidx.media3.datasource.cache.CacheDataSource] so cache keys remain stable across
 * expiring signed URLs, and routing bounded-range streams to [AuveBoundedRangeDataSource].
 */
@OptIn(UnstableApi::class)
internal class AuveResolvingUpstreamDataSource(
    private val streamingHttpClient: OkHttpClient,
    private val fallbackDelegateFactory: DefaultDataSource.Factory,
    private val lazyScheme: String,
    private val lazyHost: String,
    private val lazyQueryId: String,
) : DataSource {

    private var activeDelegate: DataSource? = null
    private var lastUri: Uri? = null

    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        // Transfer listener is propagated when opening concrete delegates if needed.
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        lastUri = uri
        val delegate = if (uri.scheme == lazyScheme && uri.host == lazyHost) {
            val trackId = uri.getQueryParameter(lazyQueryId)
                ?.takeIf { it.isNotBlank() }
                ?: throw IOException("Missing mediaId on lazy track URI: $uri")
            val resolved = AuveStreamResolverBridge.resolver?.let { bridge ->
                runBlocking { bridge.resolveFreshStream(trackId) }
            } ?: throw IOException("No LazyStreamResolver registered for $trackId")

            if (resolved.shouldUseBoundedRange()) {
                val bounded = AuveBoundedRangeDataSource(
                    httpClient = streamingHttpClient,
                    streamInfo = resolved,
                    onStreamExpired = { AuveStreamResolverBridge.invalidator?.invoke(trackId) },
                )
                activeDelegate = bounded
                return bounded.open(dataSpec)
            } else {
                val direct = fallbackDelegateFactory.createDataSource()
                activeDelegate = direct
                val resolvedSpec = dataSpec.buildUpon()
                    .setUri(Uri.parse(resolved.streamUrl))
                    .apply {
                        if (resolved.requestHeaders.isNotEmpty()) {
                            setHttpRequestHeaders(resolved.requestHeaders)
                        }
                    }
                    .build()
                return direct.open(resolvedSpec)
            }
        } else {
            val direct = fallbackDelegateFactory.createDataSource()
            activeDelegate = direct
            return direct.open(dataSpec)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        activeDelegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = activeDelegate?.uri ?: lastUri

    override fun close() {
        val d = activeDelegate
        activeDelegate = null
        d?.close()
    }
}
