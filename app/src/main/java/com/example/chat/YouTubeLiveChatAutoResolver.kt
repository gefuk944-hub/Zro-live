package com.example.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

/**
 * Real live stream viewer and like counters fetched directly from YouTube for the active videoId.
 * Always defaults to 0 when offline or when real counts are unavailable (never simulated).
 */
data class LiveStreamStats(
    val videoId: String = "",
    val watchingCount: Long = 0L,
    val likeCount: Long = 0L,
    val isLive: Boolean = false
)

/**
 * Pure, zero-Client-ID YouTube Live Chat URL, own-broadcast `videoId` resolver, and real
 * watching/like stats fetcher.
 *
 * Strictly discovers the signed-in broadcaster's OWN active live stream via YouTube Studio
 * (`https://studio.youtube.com/channel/UC/livestreaming` -> `/video/<ownId>/livestreaming`)
 * and never pulls random videoIds from generic YouTube home/search feeds.
 */
object YouTubeLiveChatAutoResolver {

    const val DEFAULT_OWN_CHANNEL_HANDLE = "@ShubhamGamingSR"
    const val STUDIO_LIVESTREAM_URL = "https://studio.youtube.com/channel/UC/livestreaming"
    const val AUTO_DISCOVERY_LIVE_URL = STUDIO_LIVESTREAM_URL
    const val YOUTUBE_SIGNIN_URL =
        "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fstudio.youtube.com%2Fchannel%2FUC%2Flivestreaming"

    const val FALLBACK_CHROME_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val CHANNEL_ID_REGEX = Regex("^UC[A-Za-z0-9_-]{20,24}$")
    private val LIVE_PATH_REGEX = Regex("/(?:live|shorts|embed)/([A-Za-z0-9_-]{11})")
    private val STUDIO_VIDEO_REGEX = Regex("studio\\.youtube\\.com/video/([A-Za-z0-9_-]{11})")
    private val STUDIO_REL_VIDEO_REGEX = Regex("/video/([A-Za-z0-9_-]{11})(?:/livestreaming|/live)?")
    private val YOUTU_BE_REGEX = Regex("youtu\\.be/([A-Za-z0-9_-]{11})")
    private val CANONICAL_WATCH_REGEX = Regex("watch\\?v=([A-Za-z0-9_-]{11})")
    private val CANONICAL_LINK_REGEX =
        Regex("<link[^>]+rel=[\"']canonical[\"'][^>]+href=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val VIDEO_DETAILS_ID_REGEX =
        Regex("\"videoDetails\"\\s*:\\s*\\{[^}]{0,400}\"videoId\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")
    private val STUDIO_ACTIVE_BROADCAST_JSON_REGEX =
        Regex("\"(?:broadcastId|externalVideoId)\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")

    // Real YouTube HTML/JSON live viewer & like extractors (no fabricated values)
    private val CONCURRENT_VIEWERS_REGEX = Regex("\"concurrentViewers\"\\s*:\\s*\"(\\d+)\"")
    private val IS_LIVE_TRUE_REGEX = Regex("\"isLive\"\\s*:\\s*true")
    private val IS_LIVE_NOW_TRUE_REGEX = Regex("\"isLiveNow\"\\s*:\\s*true")
    private val ORIGINAL_VIEW_COUNT_REGEX = Regex("\"originalViewCount\"\\s*:\\s*\"(\\d+)\"")
    private val WATCHING_SIMPLE_TEXT_REGEX = Regex("\"([0-9,]+)\\s+watching(?:\\s+now)?\"", RegexOption.IGNORE_CASE)
    private val WATCHING_RUNS_REGEX = Regex("\"text\"\\s*:\\s*\"([0-9,]+)\"\\s*\\}\\s*,\\s*\\{\\s*\"text\"\\s*:\\s*\"\\s*watching", RegexOption.IGNORE_CASE)

    private val LIKE_COUNT_JSON_REGEX = Regex("\"likeCount\"\\s*:\\s*(\\d+)")
    private val LIKES_LABEL_REGEX = Regex("\"label\"\\s*:\\s*\"([0-9,]+)\\s+likes?\"", RegexOption.IGNORE_CASE)
    private val LIKE_ALONG_WITH_REGEX = Regex("like this video along with ([0-9,]+) other", RegexOption.IGNORE_CASE)
    private val LIKES_FACTOID_REGEX = Regex("\"factoidRenderer\"\\s*:\\s*\\{[^}]{0,220}\"simpleText\"\\s*:\\s*\"([0-9.,KMBkmb]+)\"[^}]{0,140}\"Likes\"", RegexOption.IGNORE_CASE)

    /**
     * Produces a clean Chrome-compatible User-Agent without `; wv` or `Version/4.0` so Google
     * sign-in cookies share cleanly across WebViews without triggering sign-in loops.
     */
    fun sanitizeWebViewUserAgent(rawUa: String?): String {
        val base = rawUa?.trim().orEmpty()
        if (base.isEmpty()) return FALLBACK_CHROME_USER_AGENT
        val cleaned = base
            .replace("; wv", "", ignoreCase = true)
            .replace(Regex("Version/[0-9.]+\\s*"), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        return cleaned.ifBlank { FALLBACK_CHROME_USER_AGENT }
    }

    fun isValidVideoId(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        return VIDEO_ID_REGEX.matches(trimmed)
    }

    /**
     * Extracts an 11-char YouTube `videoId` from any YouTube watch, `/live/`, `youtu.be`,
     * `live_chat`, or `studio.youtube.com/video/<id>/livestreaming` URL (or raw ID).
     */
    fun extractVideoIdFromUrl(rawInput: String?): String? {
        val input = rawInput?.trim().orEmpty()
        if (input.isEmpty()) return null
        if (isValidVideoId(input)) return input

        // 1. Query parameter ?v= or &v=
        val parsed = runCatching { URI(input) }.getOrNull()
        val query = parsed?.rawQuery.orEmpty()
        if (query.isNotEmpty()) {
            query.split('&').forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val key = pair.substring(0, idx)
                    val value = pair.substring(idx + 1)
                    if (key == "v" && isValidVideoId(value)) {
                        return value
                    }
                }
            }
        }

        // 2. YouTube Studio livestream URL: https://studio.youtube.com/video/<id>/livestreaming
        STUDIO_VIDEO_REGEX.find(input)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }

        // 3. /live/<id>, /shorts/<id>, /embed/<id>
        LIVE_PATH_REGEX.find(input)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }

        // 4. Short URL https://youtu.be/<id>
        YOUTU_BE_REGEX.find(input)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }

        // 5. Generic watch?v=<id> fallback
        CANONICAL_WATCH_REGEX.find(input)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }

        return null
    }

    /**
     * Returns true ONLY if [url] belongs to the signed-in broadcaster's own livestream/studio
     * or an explicit live_chat/live watch destination — never generic YouTube home/search feeds.
     */
    fun isOwnBroadcastDiscoveryUrl(url: String?): Boolean {
        val lower = url?.trim()?.lowercase(Locale.US).orEmpty()
        if (lower.isEmpty()) return false
        if (lower.contains("studio.youtube.com/video/")) return true
        if (lower.contains("studio.youtube.com") && lower.contains("livestreaming")) return true
        if (lower.contains("youtube.com/live_chat")) return true
        if (LIVE_PATH_REGEX.containsMatchIn(lower)) return true
        if (YOUTU_BE_REGEX.containsMatchIn(lower)) return true
        return false
    }

    /**
     * Strict own-stream `videoId` extractor for floating auto-chat.
     * Rejects generic YouTube home/feed/search pages so the floating chat NEVER locks onto
     * someone else's random live stream.
     */
    fun extractOwnBroadcastVideoId(pageUrl: String?, payload: String? = null): String? {
        val url = pageUrl?.trim().orEmpty()
        // Reject YouTube home, search, trending, or generic /live hub pages that list other creators
        val lowerUrl = url.lowercase(Locale.US)
        val isGenericFeedPage = lowerUrl.contains("youtube.com/results") ||
            lowerUrl.contains("youtube.com/feed") ||
            lowerUrl.contains("youtube.com/gaming") ||
            lowerUrl.matches(Regex("^https?://(www\\.|m\\.)?youtube\\.com/?(\\?.*)?$")) ||
            lowerUrl.matches(Regex("^https?://(www\\.|m\\.)?youtube\\.com/live/?(\\?.*)?$"))
        if (isGenericFeedPage) return null

        // 1. Direct Studio or live_chat or /live/<id> URL
        if (isOwnBroadcastDiscoveryUrl(url)) {
            extractVideoIdFromUrl(url)?.let { return it }
        }

        // 2. Payload from Studio livestreaming DOM (only accepted when on studio.youtube.com)
        val text = payload?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (lowerUrl.contains("studio.youtube.com")) {
            STUDIO_VIDEO_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }
            STUDIO_REL_VIDEO_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }
            STUDIO_ACTIVE_BROADCAST_JSON_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }
            extractVideoIdFromUrl(text)?.let { return it }
        }
        return null
    }

    /**
     * Backwards-compatible helper extracting videoId from explicit URLs or Studio payloads.
     */
    fun extractVideoIdFromWebPayload(payload: String?): String? {
        val text = payload?.trim().orEmpty()
        if (text.isEmpty()) return null
        extractVideoIdFromUrl(text)?.let { return it }
        STUDIO_REL_VIDEO_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }
        STUDIO_ACTIVE_BROADCAST_JSON_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }
        return null
    }

    /**
     * Builds the official dark-theme popout YouTube Live Chat URL for [videoIdOrUrl].
     * Returns null if no valid 11-char videoId can be extracted.
     */
    fun buildPopoutLiveChatUrl(videoIdOrUrl: String?): String? {
        val id = extractVideoIdFromUrl(videoIdOrUrl) ?: return null
        return "https://www.youtube.com/live_chat?is_popout=1&v=$id&dark_theme=1"
    }

    /**
     * Builds the strict own-channel `/live` endpoint for [channelHandleOrUrl] (defaults to
     * `@ShubhamGamingSR` when blank). Never builds YouTube Home, Search, or generic `/live` hub URLs.
     */
    fun buildOwnChannelLiveUrl(channelHandleOrUrl: String? = null): String {
        val raw = channelHandleOrUrl?.trim().orEmpty()
        if (raw.isEmpty()) {
            return "https://www.youtube.com/$DEFAULT_OWN_CHANNEL_HANDLE/live"
        }
        val lower = raw.lowercase(Locale.US)
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val cleaned = raw.trimEnd('/')
            return when {
                cleaned.endsWith("/live", ignoreCase = true) -> cleaned
                cleaned.contains("/@") || cleaned.contains("/channel/") || cleaned.contains("/c/") -> "$cleaned/live"
                else -> "https://www.youtube.com/$DEFAULT_OWN_CHANNEL_HANDLE/live"
            }
        }
        if (CHANNEL_ID_REGEX.matches(raw)) {
            return "https://www.youtube.com/channel/$raw/live"
        }
        val handle = if (raw.startsWith("@")) raw.trimEnd('/') else "@${raw.trimStart('@').trimEnd('/')}"
        return "https://www.youtube.com/$handle/live"
    }

    /**
     * Returns true ONLY for YouTube popout live chat URLs so the floating chat WebView can
     * never navigate to YouTube Home, Search, or Sign-In browse pages.
     */
    fun isAllowedPopoutChatUrl(url: String?): Boolean {
        val lower = url?.trim()?.lowercase(Locale.US).orEmpty()
        return lower.startsWith("https://www.youtube.com/live_chat") ||
            lower.startsWith("https://m.youtube.com/live_chat") ||
            lower.startsWith("https://youtube.com/live_chat")
    }

    /**
     * Strictly parses the broadcaster's OWN active live stream `videoId` from their channel's
     * `/live` page HTML. Returns `null` when the channel is offline or not actively broadcasting
     * so we NEVER pull another creator's stream or a past VOD.
     */
    fun parseOwnChannelLiveVideoIdFromHtml(html: String, finalUrl: String? = null): String? {
        if (html.isBlank()) return null
        val confirmedLive = IS_LIVE_NOW_TRUE_REGEX.containsMatchIn(html) ||
            IS_LIVE_TRUE_REGEX.containsMatchIn(html) ||
            CONCURRENT_VIEWERS_REGEX.containsMatchIn(html)
        if (!confirmedLive) return null

        // 1. Canonical <link rel="canonical" href="https://www.youtube.com/watch?v=...">
        CANONICAL_LINK_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { canonicalHref ->
            extractVideoIdFromUrl(canonicalHref)?.let { return it }
        }
        // 2. videoDetails.videoId from ytInitialPlayerResponse on the own-channel /live page
        VIDEO_DETAILS_ID_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
            if (isValidVideoId(id)) return id
        }
        // 3. Redirected watch URL if finalUrl is a watch?v=... destination
        if (!finalUrl.isNullOrBlank()) {
            extractVideoIdFromUrl(finalUrl)?.let { return it }
        }
        return null
    }

    /**
     * Resolves the active live `videoId` strictly from the user's OWN YouTube channel `/live` URL
     * in the background (without ever opening a YouTube browse or Sign-In page in the WebView).
     */
    suspend fun resolveOwnChannelLiveVideoId(
        channelHandleOrUrl: String? = null,
        cookieHeader: String? = null
    ): String? = withContext(Dispatchers.IO) {
        val targetUrl = buildOwnChannelLiveUrl(channelHandleOrUrl)
        var conn: HttpURLConnection? = null
        try {
            val url = URL(targetUrl)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 7_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", FALLBACK_CHROME_USER_AGENT)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                if (!cookieHeader.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookieHeader)
                }
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val finalUrl = conn.url?.toString()
            val sb = StringBuilder(65_536)
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val buf = CharArray(8_192)
                var totalRead = 0
                val maxChars = 750_000
                while (totalRead < maxChars) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                    totalRead += n
                }
            }
            parseOwnChannelLiveVideoIdFromHtml(sb.toString(), finalUrl)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Formats viewer/like counts compactly for the floating header (e.g., 0, 42, 1.2K, 1.5M).
     */
    fun formatCompactCount(count: Long): String {
        val safe = count.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000L -> String.format(Locale.US, "%.1fM", safe / 1_000_000.0).replace(".0M", "M")
            safe >= 10_000L -> String.format(Locale.US, "%.0fK", safe / 1_000.0)
            safe >= 1_000L -> String.format(Locale.US, "%.1fK", safe / 1_000.0).replace(".0K", "K")
            else -> safe.toString()
        }
    }

    /**
     * Parses ONLY real concurrent watching and like counts from YouTube's watch page HTML.
     * Never simulates or guesses values — returns 0 when the stream has 0 viewers/likes or is offline.
     */
    fun parseRealLiveStatsFromHtml(videoId: String, html: String): LiveStreamStats {
        if (html.isBlank()) return LiveStreamStats(videoId = videoId)
        val isLive = IS_LIVE_TRUE_REGEX.containsMatchIn(html) ||
            CONCURRENT_VIEWERS_REGEX.containsMatchIn(html) ||
            WATCHING_SIMPLE_TEXT_REGEX.containsMatchIn(html) ||
            WATCHING_RUNS_REGEX.containsMatchIn(html)

        val watching = CONCURRENT_VIEWERS_REGEX.find(html)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: WATCHING_SIMPLE_TEXT_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { parseNumberToken(it) }
            ?: WATCHING_RUNS_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { parseNumberToken(it) }
            ?: if (isLive) {
                ORIGINAL_VIEW_COUNT_REGEX.find(html)?.groupValues?.getOrNull(1)?.toLongOrNull()
            } else {
                null
            }
            ?: 0L

        val likes = LIKE_COUNT_JSON_REGEX.find(html)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: LIKES_LABEL_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { parseNumberToken(it) }
            ?: LIKE_ALONG_WITH_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { parseNumberToken(it) }
            ?: LIKES_FACTOID_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { parseCompactNumberToken(it) }
            ?: 0L

        return LiveStreamStats(
            videoId = videoId,
            watchingCount = watching.coerceAtLeast(0L),
            likeCount = likes.coerceAtLeast(0L),
            isLive = isLive
        )
    }

    /**
     * Fetches real-time concurrent watching & like counts directly from YouTube for [videoId].
     */
    suspend fun fetchRealLiveStats(
        videoId: String,
        cookieHeader: String? = null
    ): LiveStreamStats = withContext(Dispatchers.IO) {
        val cleanId = extractVideoIdFromUrl(videoId) ?: return@withContext LiveStreamStats()
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://www.youtube.com/watch?v=$cleanId&hl=en")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 7_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", FALLBACK_CHROME_USER_AGENT)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                if (!cookieHeader.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookieHeader)
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext LiveStreamStats(videoId = cleanId)
            }
            val sb = StringBuilder(65_536)
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val buf = CharArray(8_192)
                var totalRead = 0
                val maxChars = 900_000
                while (totalRead < maxChars) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                    totalRead += n
                }
            }
            parseRealLiveStatsFromHtml(cleanId, sb.toString())
        } catch (_: Exception) {
            LiveStreamStats(videoId = cleanId)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun parseNumberToken(raw: String): Long? =
        raw.replace(",", "").trim().toLongOrNull()

    private fun parseCompactNumberToken(raw: String): Long? {
        val cleaned = raw.trim().replace(",", "").uppercase(Locale.US)
        if (cleaned.isEmpty()) return null
        return when {
            cleaned.endsWith("M") -> cleaned.dropLast(1).toDoubleOrNull()?.let { (it * 1_000_000.0).toLong() }
            cleaned.endsWith("K") -> cleaned.dropLast(1).toDoubleOrNull()?.let { (it * 1_000.0).toLong() }
            cleaned.endsWith("B") -> cleaned.dropLast(1).toDoubleOrNull()?.let { (it * 1_000_000_000.0).toLong() }
            else -> cleaned.toLongOrNull()
        }
    }

    /**
     * CSS/JS injected into `youtube.com/live_chat` to hide YouTube's sign-in prompts, restricted
     * participation banners, and consent dialogs so ONLY the clean dark native chat list displays.
     */
    val HIDE_LIVE_CHAT_SIGNIN_CSS_JS: String = """
        (function() {
          try {
            var styleId = 'zro-clean-live-chat-css';
            if (!document.getElementById(styleId)) {
              var s = document.createElement('style');
              s.id = styleId;
              s.textContent =
                'html, body, yt-live-chat-app, yt-live-chat-renderer, #chat-messages, #item-scroller { background: #0B0D10 !important; } ' +
                'yt-live-chat-restricted-participation-renderer, ' +
                'yt-live-chat-viewer-engagement-message-renderer, ' +
                'yt-live-chat-banner-manager, ' +
                'yt-live-chat-header-renderer, ' +
                'ytd-consent-bump-v2-lightbox, ' +
                'tp-yt-paper-dialog, ' +
                '#action-panel, ' +
                '#signin-button, ' +
                'a[href*="accounts.google.com"], ' +
                'a[href*="ServiceLogin"] { display: none !important; height: 0 !important; min-height: 0 !important; padding: 0 !important; margin: 0 !important; }';
              (document.head || document.documentElement).appendChild(s);
            }
          } catch (e) {}
        })();
    """.trimIndent()

    /**
     * JavaScript probe executed inside YouTube Studio livestreaming page to discover ONLY the
     * signed-in creator's active broadcast `videoId` (never scrapes generic YouTube home/search feeds).
     */
    val AUTO_DETECT_VIDEO_ID_JS: String = """
        (function() {
          try {
            var href = window.location.href || '';
            if (href.indexOf('studio.youtube.com/video/') !== -1) {
              return href;
            }
            if (href.indexOf('studio.youtube.com') !== -1) {
              var liveLink = document.querySelector('a[href*="/video/"][href*="livestreaming"], a[href*="youtube.com/watch?v="], a[href*="youtu.be/"]');
              if (liveLink && liveLink.href) return liveLink.href;
              var html = document.documentElement ? document.documentElement.innerHTML : '';
              var mStudio = html.match(/\/video\/([A-Za-z0-9_-]{11})\/livestreaming/);
              if (mStudio && mStudio[1]) return 'https://studio.youtube.com/video/' + mStudio[1] + '/livestreaming';
              var mBroadcast = html.match(/"(?:broadcastId|externalVideoId)"\s*:\s*"([A-Za-z0-9_-]{11})"/);
              if (mBroadcast && mBroadcast[1]) return 'https://studio.youtube.com/video/' + mBroadcast[1] + '/livestreaming';
            }
            return '';
          } catch (e) {
            return '';
          }
        })();
    """.trimIndent()
}
