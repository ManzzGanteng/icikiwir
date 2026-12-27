package com.auve.api

import com.auve.core.model.LiveStreamItem
import com.auve.core.model.LiveStreamStatus
import com.auve.core.model.MediaSourcePlatform
import com.auve.core.model.PlaybackIntegrationType
import com.auve.core.model.VideoItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Lightweight parser converting YouTube InnerTube `WEB` search JSON responses
 * into normalized AUVE [VideoItem] and [LiveStreamItem] models without login.
 */
object AuveApiWebParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseVideos(rawJson: String, category: String? = null, limit: Int = 20): List<VideoItem> {
        val renderers = extractVideoRenderers(rawJson)
        val results = ArrayList<VideoItem>(minOf(renderers.size, limit))
        for (renderer in renderers) {
            if (results.size >= limit) break
            val videoId = renderer["videoId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: continue
            if (isLiveRenderer(renderer)) continue
            val title = readText(renderer["title"]) ?: continue
            val channelName = readText(renderer["ownerText"])
                ?: readText(renderer["longBylineText"])
                ?: "YouTube"
            val channelId = readChannelId(renderer["ownerText"])
                ?: readChannelId(renderer["longBylineText"])
            val thumbnailUrl = readLastThumbnailUrl(renderer["thumbnail"])
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            val channelAvatar = readLastThumbnailUrl(
                renderer["channelThumbnailSupportedRenderers"]
                    ?.jsonObjectOrNull()
                    ?.get("channelThumbnailWithLinkRenderer")
                    ?.jsonObjectOrNull()
                    ?.get("thumbnail"),
            )
            val durationSeconds = AuveApiMapper.parseDurationSeconds(readText(renderer["lengthText"]))
            val views = AuveApiMapper.parseCountText(
                readText(renderer["viewCountText"]) ?: readText(renderer["shortViewCountText"]),
            )
            val published = readText(renderer["publishedTimeText"])
            val description = readSnippetDescription(renderer)

            results += VideoItem(
                id = "${AuveApiConfig.VIDEO_ID_PREFIX}$videoId",
                title = title,
                description = description,
                channelName = channelName,
                channelId = channelId,
                channelAvatarUrl = channelAvatar,
                thumbnailUrl = thumbnailUrl,
                durationSeconds = durationSeconds,
                viewCount = views,
                publishedAtIso = published,
                category = category,
                platform = MediaSourcePlatform.YOUTUBE,
                integrationType = PlaybackIntegrationType.OFFICIAL_EMBED,
                embedUrl = AuveApiMapper.buildEmbedUrl(videoId),
                watchUrl = AuveApiMapper.buildWatchUrl(videoId),
                isAdFreeGuaranteed = false,
            )
        }
        return results
    }

    fun parseLiveStreams(rawJson: String, category: String? = null, limit: Int = 20): List<LiveStreamItem> {
        val renderers = extractVideoRenderers(rawJson)
        val results = ArrayList<LiveStreamItem>(minOf(renderers.size, limit))
        for (renderer in renderers) {
            if (results.size >= limit) break
            val videoId = renderer["videoId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: continue
            if (!isLiveRenderer(renderer)) continue
            val title = readText(renderer["title"]) ?: continue
            val channelName = readText(renderer["ownerText"])
                ?: readText(renderer["longBylineText"])
                ?: "YouTube Live"
            val channelId = readChannelId(renderer["ownerText"])
                ?: readChannelId(renderer["longBylineText"])
            val thumbnailUrl = readLastThumbnailUrl(renderer["thumbnail"])
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            val channelAvatar = readLastThumbnailUrl(
                renderer["channelThumbnailSupportedRenderers"]
                    ?.jsonObjectOrNull()
                    ?.get("channelThumbnailWithLinkRenderer")
                    ?.jsonObjectOrNull()
                    ?.get("thumbnail"),
            )
            val viewerCountText = readText(renderer["viewCountText"]) ?: readText(renderer["shortViewCountText"])
            val viewers = AuveApiMapper.parseCountText(viewerCountText)
                .takeIf { it > 0L }
                ?.coerceAtMost(Int.MAX_VALUE.toLong())
                ?.toInt()

            results += LiveStreamItem(
                id = "${AuveApiConfig.LIVE_ID_PREFIX}$videoId",
                title = title,
                channelName = channelName,
                channelId = channelId,
                channelAvatarUrl = channelAvatar,
                thumbnailUrl = thumbnailUrl,
                category = category,
                viewerCount = viewers,
                status = LiveStreamStatus.LIVE,
                platform = MediaSourcePlatform.YOUTUBE,
                integrationType = PlaybackIntegrationType.OFFICIAL_EMBED,
                embedUrl = AuveApiMapper.buildEmbedUrl(videoId),
                watchUrl = AuveApiMapper.buildWatchUrl(videoId),
                isAdFreeGuaranteed = false,
            )
        }
        return results
    }

    private fun extractVideoRenderers(rawJson: String): List<JsonObject> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return emptyList()
        val sections = root["contents"]
            ?.jsonObjectOrNull()
            ?.get("twoColumnSearchResultsRenderer")
            ?.jsonObjectOrNull()
            ?.get("primaryContents")
            ?.jsonObjectOrNull()
            ?.get("sectionListRenderer")
            ?.jsonObjectOrNull()
            ?.get("contents")
            ?.jsonArrayOrNull()
            ?: return emptyList()

        val found = ArrayList<JsonObject>()
        for (section in sections) {
            val items = section.jsonObjectOrNull()
                ?.get("itemSectionRenderer")
                ?.jsonObjectOrNull()
                ?.get("contents")
                ?.jsonArrayOrNull()
                ?: continue
            for (item in items) {
                val obj = item.jsonObjectOrNull() ?: continue
                obj["videoRenderer"]?.jsonObjectOrNull()?.let(found::add)
            }
        }
        return found
    }

    private fun isLiveRenderer(renderer: JsonObject): Boolean {
        val badges = renderer["badges"]?.jsonArrayOrNull().orEmpty()
        for (badge in badges) {
            val meta = badge.jsonObjectOrNull()
                ?.get("metadataBadgeRenderer")
                ?.jsonObjectOrNull()
                ?: continue
            val style = meta["style"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val label = meta["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (style.contains("LIVE", ignoreCase = true) || label.equals("LIVE", ignoreCase = true)) {
                return true
            }
        }
        val overlays = renderer["thumbnailOverlays"]?.jsonArrayOrNull().orEmpty()
        for (overlay in overlays) {
            val timeStatus = overlay.jsonObjectOrNull()
                ?.get("thumbnailOverlayTimeStatusRenderer")
                ?.jsonObjectOrNull()
                ?: continue
            val style = timeStatus["style"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val text = readText(timeStatus["text"]).orEmpty()
            if (style.equals("LIVE", ignoreCase = true) || text.equals("LIVE", ignoreCase = true)) {
                return true
            }
        }
        val viewText = readText(renderer["viewCountText"]).orEmpty()
        return viewText.contains("watching", ignoreCase = true) ||
            viewText.contains("sedang menonton", ignoreCase = true)
    }

    private fun readText(element: JsonElement?): String? {
        val obj = element.jsonObjectOrNull() ?: return null
        obj["simpleText"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
        val runs = obj["runs"]?.jsonArrayOrNull() ?: return null
        return runs.mapNotNull { it.jsonObjectOrNull()?.get("text")?.jsonPrimitive?.contentOrNull }
            .joinToString("")
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private fun readChannelId(element: JsonElement?): String? {
        val firstRun = element.jsonObjectOrNull()?.get("runs")?.jsonArrayOrNull()?.firstOrNull()
            ?.jsonObjectOrNull() ?: return null
        return firstRun["navigationEndpoint"]
            ?.jsonObjectOrNull()
            ?.get("browseEndpoint")
            ?.jsonObjectOrNull()
            ?.get("browseId")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    }

    private fun readLastThumbnailUrl(element: JsonElement?): String? =
        element.jsonObjectOrNull()
            ?.get("thumbnails")
            ?.jsonArrayOrNull()
            ?.lastOrNull()
            ?.jsonObjectOrNull()
            ?.get("url")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }

    private fun readSnippetDescription(renderer: JsonObject): String? {
        val snippets = renderer["detailedMetadataSnippets"]?.jsonArrayOrNull() ?: return null
        val first = snippets.firstOrNull()?.jsonObjectOrNull() ?: return null
        return readText(first["snippetText"])
    }

    private fun JsonElement?.jsonObjectOrNull(): JsonObject? = this as? JsonObject
    private fun JsonElement?.jsonArrayOrNull(): JsonArray? = this as? JsonArray
    private val JsonElement.jsonPrimitive: JsonPrimitive
        get() = this as JsonPrimitive
}
