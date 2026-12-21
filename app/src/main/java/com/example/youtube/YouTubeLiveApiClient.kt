package com.example.youtube

import com.example.data.model.StreamVisibility
import com.example.data.model.VideoResolution
import com.example.data.model.YouTubeChannelProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class YouTubeAutoStreamSetupResult(
    val rtmpUrl: String,
    val streamKey: String,
    val broadcastId: String,
    val streamId: String,
    val videoId: String,
    val broadcastTitle: String,
    val cdnResolution: String = "",
    val cdnFrameRate: String = ""
)

class YouTubeApiHttpException(
    val statusCode: Int,
    val errorReason: String,
    message: String
) : IllegalStateException(message)

/**
 * YouTube Data API v3 REST client using user-scoped OAuth Bearer tokens.
 * Automates fetching channel profile metadata (never email PII) and
 * creating + binding LiveBroadcast + LiveStream RTMP endpoints in 1 tap.
 */
class YouTubeLiveApiClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun fetchOwnedChannels(accessToken: String): Result<List<YouTubeChannelProfile>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val collected = ArrayList<YouTubeChannelProfile>()
                var nextPageToken: String? = null
                var pageGuard = 0
                do {
                    val urlBuilder = StringBuilder(
                        "https://www.googleapis.com/youtube/v3/channels?part=snippet,statistics&mine=true&maxResults=50"
                    )
                    if (!nextPageToken.isNullOrBlank()) {
                        urlBuilder.append("&pageToken=")
                            .append(java.net.URLEncoder.encode(nextPageToken, "UTF-8"))
                    }
                    val req = Request.Builder()
                        .url(urlBuilder.toString())
                        .header("Authorization", "Bearer $accessToken")
                        .get()
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw IllegalStateException(
                                extractApiError(body, "Failed to fetch YouTube channel (HTTP ${resp.code}).")
                            )
                        }
                        collected.addAll(parseChannelsJson(body))
                        nextPageToken = JSONObject(body).optString("nextPageToken", "").takeIf { it.isNotBlank() }
                    }
                    pageGuard++
                } while (nextPageToken != null && pageGuard < 5)

                if (collected.isEmpty()) {
                    throw IllegalStateException("This Google account has no YouTube channel created.")
                }
                collected.distinctBy { it.channelId }
            }
        }

    suspend fun fetchOwnedChannel(accessToken: String): Result<YouTubeChannelProfile> =
        fetchOwnedChannels(accessToken).mapCatching { list ->
            list.firstOrNull()
                ?: throw IllegalStateException("This Google account has no YouTube channel created.")
        }

    suspend fun autoSetupLiveStream(
        accessToken: String,
        title: String,
        description: String,
        visibility: StreamVisibility,
        resolution: VideoResolution,
        fps: Int
    ): Result<YouTubeAutoStreamSetupResult> = withContext(Dispatchers.IO) {
        runCatching {
            val (broadcastPayloadJson, streamPayloadJson) = buildAutoSetupPayloadsJson(
                title = title,
                description = description,
                visibility = visibility,
                resolution = resolution,
                fps = fps
            )
            val safeTitle = broadcastPayloadJson.optJSONObject("snippet")?.optString("title")
                ?: "Zro live Gaming Stream"

            // 1. Create liveBroadcast (ultra-low latency)
            val broadcastReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/liveBroadcasts?part=id,snippet,contentDetails,status")
                .header("Authorization", "Bearer $accessToken")
                .post(broadcastPayloadJson.toString().toRequestBody(jsonMediaType))
                .build()

            val broadcastId = httpClient.newCall(broadcastReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException(extractApiError(body, "Could not create YouTube broadcast (HTTP ${resp.code}). Make sure live streaming is enabled on this channel."))
                }
                parseBroadcastId(body)
            }

            val cdnJson = streamPayloadJson.optJSONObject("cdn")
            val requestedRes = cdnJson?.optString("resolution").orEmpty()
            val requestedFps = cdnJson?.optString("frameRate").orEmpty()
            android.util.Log.i(
                "YouTubeLiveApiClient",
                "Creating YouTube liveStream with cdn.resolution=$requestedRes, cdn.frameRate=$requestedFps (from app ${resolution.name} @ ${fps}fps)"
            )

            // 2. Create reusable liveStream RTMP ingestion resource
            val streamReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/liveStreams?part=id,snippet,cdn,status")
                .header("Authorization", "Bearer $accessToken")
                .post(streamPayloadJson.toString().toRequestBody(jsonMediaType))
                .build()

            val (streamId, rtmpUrl, streamKey) = httpClient.newCall(streamReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException(extractApiError(body, "Could not create YouTube RTMP stream key (HTTP ${resp.code})."))
                }
                parseLiveStreamIngestion(body)
            }

            // 3. Bind liveBroadcast <-> liveStream
            val bindReq = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/liveBroadcasts/bind?id=$broadcastId&part=id,snippet,contentDetails,status&streamId=$streamId")
                .header("Authorization", "Bearer $accessToken")
                .post("".toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(bindReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException(extractApiError(body, "Failed to bind RTMP stream to broadcast (HTTP ${resp.code})."))
                }
            }

            YouTubeAutoStreamSetupResult(
                rtmpUrl = rtmpUrl,
                streamKey = streamKey,
                broadcastId = broadcastId,
                streamId = streamId,
                videoId = broadcastId,
                broadcastTitle = safeTitle,
                cdnResolution = requestedRes,
                cdnFrameRate = requestedFps
            )
        }
    }

    /**
     * Updates an existing/reused YouTube `liveStreams` resource so its `cdn.resolution` and
     * `cdn.frameRate` strictly match the app's current broadcast settings (e.g. `1080p` / `60fps`).
     */
    suspend fun updateLiveStreamCdn(
        accessToken: String,
        streamId: String,
        title: String,
        resolution: VideoResolution,
        fps: Int
    ): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = accessToken.trim()
            val cleanStreamId = streamId.trim()
            require(cleanToken.isNotBlank()) { "Missing YouTube OAuth access token." }
            require(cleanStreamId.isNotBlank()) { "Missing YouTube liveStream ID." }

            val payload = buildUpdateStreamPayloadJson(
                streamId = cleanStreamId,
                title = title,
                resolution = resolution,
                fps = fps
            )
            val ytRes = payload.getJSONObject("cdn").getString("resolution")
            val ytFps = payload.getJSONObject("cdn").getString("frameRate")
            android.util.Log.i(
                "YouTubeLiveApiClient",
                "Updating YouTube liveStream $cleanStreamId -> cdn.resolution=$ytRes, cdn.frameRate=$ytFps (from app ${resolution.name} @ ${fps}fps)"
            )

            val req = Request.Builder()
                .url("https://www.googleapis.com/youtube/v3/liveStreams?part=id,snippet,cdn")
                .header("Authorization", "Bearer $cleanToken")
                .put(payload.toString().toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val (errMsg, errReason) = extractApiErrorDetails(
                        body,
                        "Failed to update YouTube stream resolution/FPS (HTTP ${resp.code})."
                    )
                    throw YouTubeApiHttpException(
                        statusCode = resp.code,
                        errorReason = errReason,
                        message = errMsg
                    )
                }
                ytRes to ytFps
            }
        }
    }

    /**
     * Transitions an active YouTube LiveBroadcast (e.g. `broadcastStatus = "complete"`) using the
     * YouTube Data API v3 `liveBroadcasts.transition` endpoint with `part=status`.
     */
    suspend fun transitionBroadcast(
        accessToken: String,
        broadcastId: String,
        broadcastStatus: String = "complete"
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanToken = accessToken.trim()
            val cleanBroadcastId = broadcastId.trim()
            require(cleanToken.isNotBlank()) { "Missing YouTube OAuth access token." }
            require(cleanBroadcastId.isNotBlank()) { "Missing active YouTube broadcastId." }

            val req = Request.Builder()
                .url(buildTransitionBroadcastUrl(cleanBroadcastId, broadcastStatus))
                .header("Authorization", "Bearer $cleanToken")
                .post("".toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val (errMsg, errReason) = extractApiErrorDetails(
                        body,
                        "Failed to end YouTube broadcast (HTTP ${resp.code})."
                    )
                    if (isAlreadyCompleteError(resp.code, errReason, errMsg)) {
                        return@runCatching broadcastStatus
                    }
                    throw YouTubeApiHttpException(
                        statusCode = resp.code,
                        errorReason = errReason,
                        message = errMsg
                    )
                }
                parseTransitionLifeCycleStatus(body).ifBlank { broadcastStatus }
            }
        }
    }

    private fun isoNowUtc(): String = formatIsoNowUtc()

    companion object {
        fun buildTransitionBroadcastUrl(
            broadcastId: String,
            broadcastStatus: String = "complete"
        ): String {
            val encodedId = java.net.URLEncoder.encode(broadcastId.trim(), "UTF-8")
            val encodedStatus = java.net.URLEncoder.encode(broadcastStatus.trim(), "UTF-8")
            return "https://www.googleapis.com/youtube/v3/liveBroadcasts/transition?broadcastStatus=$encodedStatus&id=$encodedId&part=status"
        }

        fun parseTransitionLifeCycleStatus(rawJson: String): String {
            return runCatching {
                JSONObject(rawJson)
                    .optJSONObject("status")
                    ?.optString("lifeCycleStatus", "")
                    .orEmpty()
                    .trim()
            }.getOrDefault("")
        }

        fun isAlreadyCompleteError(
            statusCode: Int,
            errorReason: String,
            errorMessage: String
        ): Boolean {
            if (statusCode != 400 && statusCode != 403) return false
            if (errorReason.equals("redundantTransition", ignoreCase = true)) return true
            return errorMessage.contains("already", ignoreCase = true) &&
                errorMessage.contains("complete", ignoreCase = true)
        }
        private fun formatIsoNowUtc(): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(System.currentTimeMillis() + 5_000L))
        }

        fun buildAutoSetupPayloadsJson(
            title: String,
            description: String,
            visibility: StreamVisibility,
            resolution: VideoResolution,
            fps: Int
        ): Pair<JSONObject, JSONObject> {
            val safeTitle = title.trim().ifBlank { "Zro live Gaming Stream" }.take(100)
            val safeDesc = description.trim().take(400)
            val privacyStatus = when (visibility) {
                StreamVisibility.PUBLIC -> "public"
                StreamVisibility.UNLISTED -> "unlisted"
                StreamVisibility.PRIVATE -> "private"
            }
            val broadcastPayload = JSONObject().apply {
                put("snippet", JSONObject().apply {
                    put("title", safeTitle)
                    put("description", safeDesc)
                    put("scheduledStartTime", formatIsoNowUtc())
                })
                put("status", JSONObject().apply {
                    put("privacyStatus", privacyStatus)
                    put("selfDeclaredMadeForKids", false)
                })
                put("contentDetails", JSONObject().apply {
                    put("enableAutoStart", true)
                    put("enableAutoStop", false)
                    put("enableLowLatency", true)
                    put("latencyPreference", "ultraLow")
                    put("monitorStream", JSONObject().apply {
                        put("enableMonitorStream", false)
                    })
                })
            }
            val ytRes = resolveYouTubeCdnResolution(resolution)
            val ytFps = resolveYouTubeCdnFrameRate(fps)
            val streamPayload = JSONObject().apply {
                put("snippet", JSONObject().apply {
                    put("title", "$safeTitle (Zro RTMP)")
                })
                put("cdn", JSONObject().apply {
                    put("frameRate", ytFps)
                    put("ingestionType", "rtmp")
                    put("resolution", ytRes)
                })
            }
            return broadcastPayload to streamPayload
        }

        fun resolveYouTubeCdnResolution(resolution: VideoResolution): String = when (resolution) {
            VideoResolution.P2160 -> "2160p"
            VideoResolution.P1440 -> "1440p"
            VideoResolution.P1080 -> "1080p"
            VideoResolution.P720 -> "720p"
            VideoResolution.P480 -> "480p"
            VideoResolution.P360 -> "360p"
            else -> "240p"
        }

        fun resolveYouTubeCdnFrameRate(fps: Int): String =
            if (fps >= 50) "60fps" else "30fps"

        fun buildUpdateStreamPayloadJson(
            streamId: String,
            title: String,
            resolution: VideoResolution,
            fps: Int
        ): JSONObject {
            val safeTitle = title.trim().ifBlank { "Zro live Gaming Stream" }.take(100)
            val ytRes = resolveYouTubeCdnResolution(resolution)
            val ytFps = resolveYouTubeCdnFrameRate(fps)
            return JSONObject().apply {
                put("id", streamId.trim())
                put("snippet", JSONObject().apply {
                    put("title", "$safeTitle (Zro RTMP)")
                })
                put("cdn", JSONObject().apply {
                    put("frameRate", ytFps)
                    put("ingestionType", "rtmp")
                    put("resolution", ytRes)
                })
            }
        }

        fun parseChannelsJson(rawJson: String): List<YouTubeChannelProfile> {
            val root = JSONObject(rawJson)
            val items = root.optJSONArray("items")
                ?: throw IllegalStateException("No YouTube channel found on this Google account.")
            if (items.length() == 0) {
                throw IllegalStateException("This Google account has no YouTube channel created.")
            }
            val result = ArrayList<YouTubeChannelProfile>(items.length())
            val nowMs = System.currentTimeMillis()
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val id = item.optString("id", "").trim()
                if (id.isBlank()) continue
                val snippet = item.optJSONObject("snippet")
                val title = snippet?.optString("title", "YouTube Channel")?.ifBlank { "YouTube Channel" } ?: "YouTube Channel"
                val handle = snippet?.optString("customUrl", "").orEmpty()
                val thumbs = snippet?.optJSONObject("thumbnails")
                val thumbUrl = thumbs?.optJSONObject("high")?.optString("url", "")?.takeIf { it.isNotBlank() }
                    ?: thumbs?.optJSONObject("medium")?.optString("url", "")?.takeIf { it.isNotBlank() }
                    ?: thumbs?.optJSONObject("default")?.optString("url", "")?.takeIf { it.isNotBlank() }
                    ?: ""
                val stats = item.optJSONObject("statistics")
                val subsRaw = stats?.optString("subscriberCount", "").orEmpty()
                val subText = formatSubCount(subsRaw)
                result.add(
                    YouTubeChannelProfile(
                        channelId = id,
                        channelTitle = title,
                        channelHandle = handle,
                        thumbnailUrl = thumbUrl,
                        subscriberCountText = subText,
                        connectedEpochMs = nowMs
                    )
                )
            }
            if (result.isEmpty()) {
                throw IllegalStateException("YouTube channel ID missing in API response.")
            }
            return result
        }

        fun parseChannelJson(rawJson: String): YouTubeChannelProfile =
            parseChannelsJson(rawJson).first()

        fun parseBroadcastId(rawJson: String): String {
            val root = JSONObject(rawJson)
            val id = root.optString("id", "").trim()
            if (id.isBlank()) throw IllegalStateException("YouTube broadcast ID missing in response.")
            return id
        }

        fun parseLiveStreamIngestion(rawJson: String): Triple<String, String, String> {
            val root = JSONObject(rawJson)
            val id = root.optString("id", "").trim()
            if (id.isBlank()) throw IllegalStateException("YouTube stream ID missing in response.")
            val cdn = root.optJSONObject("cdn")
            val ingestion = cdn?.optJSONObject("ingestionInfo")
            val rtmpUrl = ingestion?.optString("ingestionAddress", "").orEmpty().trim()
            val streamKey = ingestion?.optString("streamName", "").orEmpty().trim()
            if (rtmpUrl.isBlank() || streamKey.isBlank()) {
                throw IllegalStateException("YouTube did not return RTMP URL / Stream Key.")
            }
            return Triple(id, rtmpUrl, streamKey)
        }

        private fun formatSubCount(raw: String): String {
            val count = raw.toLongOrNull() ?: return ""
            return when {
                count >= 1_000_000L -> String.format(Locale.US, "%.1fM subs", count / 1_000_000f)
                count >= 1_000L -> String.format(Locale.US, "%.1fK subs", count / 1_000f)
                else -> "$count subs"
            }
        }

        private fun extractApiErrorDetails(rawBody: String, fallback: String): Pair<String, String> {
            return runCatching {
                val obj = JSONObject(rawBody)
                val err = obj.optJSONObject("error")
                val msg = err?.optString("message", "").orEmpty().trim().ifBlank { fallback }
                val errorsArr = err?.optJSONArray("errors")
                val reason = if (errorsArr != null && errorsArr.length() > 0) {
                    errorsArr.optJSONObject(0)?.optString("reason", "").orEmpty().trim()
                } else {
                    ""
                }
                msg to reason
            }.getOrDefault(fallback to "")
        }

        private fun extractApiError(rawBody: String, fallback: String): String =
            extractApiErrorDetails(rawBody, fallback).first
    }
}
