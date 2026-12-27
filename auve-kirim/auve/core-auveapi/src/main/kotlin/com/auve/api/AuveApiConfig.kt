package com.auve.api

import com.auve.core.model.ProviderAttribution
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Preferred audio extraction tier for [AuveApi].
 */
enum class AuveAudioQuality {
    AUTO,
    LOW,
    HIGH,
    MP4,
}

/**
 * Configuration for [AuveApi] — strictly guest/anonymous (no account login or cookies).
 */
data class AuveApiConfig(
    val appName: String = "AUVE",
    val defaultRegionCode: String = "ID",
    val defaultLanguageCode: String = "id",
    val regionFlow: Flow<String> = flowOf("ID"),
    val audioQuality: AuveAudioQuality = AuveAudioQuality.HIGH,
    val enableNativeVideoExtraction: Boolean = true,
    val maxVideoHeightPx: Int = 720,
    val streamCacheSafetyMarginMs: Long = 5L * 60L * 1_000L,
    val defaultStreamCacheTtlMs: Long = 25L * 60L * 1_000L,
) {
    companion object {
        const val PROVIDER_ID: String = "auve_api"
        const val PROVIDER_DISPLAY_NAME: String = "auveAPI"

        const val TRACK_ID_PREFIX: String = "auve|"
        const val ARTIST_ID_PREFIX: String = "auve_art|"
        const val ALBUM_ID_PREFIX: String = "auve_alb|"
        const val PLAYLIST_ID_PREFIX: String = "auve_pl|"
        const val VIDEO_ID_PREFIX: String = "auve_vid|"
        const val LIVE_ID_PREFIX: String = "auve_live|"

        // YouTube Web search `params` filters (base64 protobuf).
        const val YT_SEARCH_FILTER_VIDEO: String = "EgIQAQ=="
        const val YT_SEARCH_FILTER_LIVE: String = "EgJAAQ=="

        val ATTRIBUTION: ProviderAttribution = ProviderAttribution(
            providerId = PROVIDER_ID,
            providerName = PROVIDER_DISPLAY_NAME,
            permalinkUrl = "https://auve-music.vercel.app",
        )
    }
}
