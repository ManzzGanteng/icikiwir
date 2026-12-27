package com.auve.api

import com.auve.core.model.AudioStreamInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory expiring cache for resolved audio/video stream URLs so scrubbing,
 * retries, and quick track switches reuse valid URLs without hitting YouTube again.
 */
class AuveApiStreamCache<T>(
    private val defaultTtlMs: Long = 25L * 60L * 1_000L,
    private val safetyMarginMs: Long = 5L * 60L * 1_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class Entry<V>(
        val value: V,
        val expiresAtEpochMs: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry<T>>()

    fun get(key: String): T? {
        val entry = entries[key] ?: return null
        if (nowMs() >= entry.expiresAtEpochMs) {
            entries.remove(key, entry)
            return null
        }
        return entry.value
    }

    fun put(
        key: String,
        value: T,
        sourceExpiresAtEpochMs: Long? = null,
    ) {
        val now = nowMs()
        val effectiveExpiry = if (sourceExpiresAtEpochMs != null && sourceExpiresAtEpochMs > now) {
            (sourceExpiresAtEpochMs - safetyMarginMs).coerceAtLeast(now + 15_000L)
        } else {
            now + defaultTtlMs
        }
        entries[key] = Entry(value = value, expiresAtEpochMs = effectiveExpiry)
    }

    fun invalidate(key: String) {
        entries.remove(key)
    }

    fun clear() {
        entries.clear()
    }
}

typealias AuveAudioStreamCache = AuveApiStreamCache<AudioStreamInfo>
