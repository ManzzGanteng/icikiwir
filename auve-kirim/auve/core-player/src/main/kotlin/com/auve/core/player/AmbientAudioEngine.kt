package com.auve.core.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.auve.core.apps.AmbientLayerLevels
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Procedural real-time Ambient Soundscape mixer using Android [AudioTrack] (`PCM 16-bit`, 22.05 kHz).
 * Mixes Brown Noise, Soft Rain, Campfire crackle, and Warm Cafe murmur cleanly offline with zero
 * copyrighted audio files bundled inside the APK.
 */
class AmbientAudioEngine {
    private val sampleRate = 22_050
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    @Volatile
    private var levels: AmbientLayerLevels = AmbientLayerLevels()

    fun updateLevels(newLevels: AmbientLayerLevels) {
        levels = AmbientLayerLevels(
            brownNoise = newLevels.brownNoise.coerceIn(0f, 1f),
            rain = newLevels.rain.coerceIn(0f, 1f),
            campfire = newLevels.campfire.coerceIn(0f, 1f),
            cafe = newLevels.cafe.coerceIn(0f, 1f),
        )
        if (levels.isAnyActive) {
            startIfNeeded()
        } else {
            stop()
        }
    }

    @Synchronized
    private fun startIfNeeded() {
        if (running.get()) return
        running.set(true)
        workerThread = Thread(
            {
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(2048)

                val track = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build(),
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(sampleRate)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build(),
                        )
                        .setBufferSizeInBytes(minBuf * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }.getOrNull() ?: run {
                    running.set(false)
                    return@Thread
                }

                try {
                    track.play()
                    val buffer = ShortArray(1024)
                    var brownLast = 0f
                    var rainLP = 0f
                    var cafeLP = 0f
                    var phase = 0.0
                    val rng = Random(System.nanoTime())

                    while (running.get()) {
                        val lv = levels
                        for (i in buffer.indices) {
                            val white = rng.nextFloat() * 2f - 1f
                            // Brown noise (integrated white noise)
                            brownLast = (brownLast + 0.025f * white).coerceIn(-1f, 1f) * 0.996f
                            // Soft rain (band-limited airy hiss)
                            rainLP = rainLP * 0.72f + white * 0.28f
                            val rainSample = (white - rainLP) * 0.55f + rainLP * 0.18f
                            // Campfire (warm crackle bursts over low rumble)
                            val spark = if (rng.nextInt(900) == 0) (rng.nextFloat() * 0.85f) else 0f
                            val fireSample = brownLast * 0.65f + spark * 0.45f
                            // Warm cafe murmur (low gentle modulated noise)
                            cafeLP = cafeLP * 0.92f + white * 0.08f
                            phase += 2.0 * PI * 0.23 / sampleRate
                            val cafeMod = 0.72f + 0.28f * sin(phase).toFloat()
                            val cafeSample = cafeLP * 2.2f * cafeMod

                            val mixed = (
                                brownLast * lv.brownNoise * 0.65f +
                                    rainSample * lv.rain * 0.35f +
                                    fireSample * lv.campfire * 0.45f +
                                    cafeSample * lv.cafe * 0.35f
                                ).coerceIn(-0.95f, 0.95f)
                            buffer[i] = (mixed * Short.MAX_VALUE).toInt().toShort()
                        }
                        track.write(buffer, 0, buffer.size)
                    }
                } finally {
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
            },
            "auve-ambient-audio",
        ).apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        workerThread = null
    }
}
