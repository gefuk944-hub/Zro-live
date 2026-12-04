package com.example.chat

import java.net.URI

/**
 * Pure, zero-Client-ID YouTube Live Chat URL & videoId auto-resolver.
 *
 * Extracts the active 11-character YouTube `videoId` from signed-in WebView redirects,
 * YouTube Studio livestream URLs, channel `/live` pages, canonical HTML links, or
 * `ytInitialData` payloads — then builds the dark-theme popout live chat URL:
 *   `https://www.youtube.com/live_chat?is_popout=1&v=<videoId>&dark_theme=1`
 */
object YouTubeLiveChatAutoResolver {

    const val AUTO_DISCOVERY_LIVE_URL = "https://www.youtube.com/live"
    const val STUDIO_LIVESTREAM_URL = "https://studio.youtube.com/channel/UC/livestreaming"
    const val YOUTUBE_SIGNIN_URL = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fwww.youtube.com%2Flive"

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val LIVE_PATH_REGEX = Regex("/(?:live|shorts|embed)/([A-Za-z0-9_-]{11})")
    private val STUDIO_VIDEO_REGEX = Regex("studio\\.youtube\\.com/video/([A-Za-z0-9_-]{11})")
    private val YOUTU_BE_REGEX = Regex("youtu\\.be/([A-Za-z0-9_-]{11})")
    private val CANONICAL_WATCH_REGEX = Regex("watch\\?v=([A-Za-z0-9_-]{11})")
    private val JSON_VIDEO_ID_REGEX = Regex("\"videoId\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")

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
     * Extracts a `videoId` from a page URL, canonical link, or inline `ytInitialData` JSON snippet.
     */
    fun extractVideoIdFromWebPayload(payload: String?): String? {
        val text = payload?.trim().orEmpty()
        if (text.isEmpty()) return null
        extractVideoIdFromUrl(text)?.let { return it }
        JSON_VIDEO_ID_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { if (isValidVideoId(it)) return it }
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
     * JavaScript probe executed inside the signed-in YouTube WebView to discover the broadcaster's
     * active live stream `videoId` automatically without requiring any OAuth Client ID or manual paste.
     */
    val AUTO_DETECT_VIDEO_ID_JS: String = """
        (function() {
          try {
            var href = window.location.href || '';
            var canonicalEl = document.querySelector('link[rel="canonical"]');
            var canonical = canonicalEl ? (canonicalEl.getAttribute('href') || '') : '';
            if (canonical) return canonical;
            if (href.indexOf('watch?v=') !== -1 || href.indexOf('/live/') !== -1 || href.indexOf('/video/') !== -1) {
              return href;
            }
            if (window.ytInitialData) {
              var raw = JSON.stringify(window.ytInitialData);
              var m = raw.match(/"videoId"\s*:\s*"([A-Za-z0-9_-]{11})"/);
              if (m && m[1]) return m[1];
            }
            return href;
          } catch (e) {
            return '';
          }
        })();
    """.trimIndent()
}
