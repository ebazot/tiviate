package app.tiviate.core.streamforge

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** URL builders, extractors, and UTC date helpers for StreamForge endpoints. No java.time (Android 7 safe). */
object StreamForgeUrls {

    val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    /**
     * Matches StreamForge live endpoints:
     * - `https://host/live/{token}/{channelId}.{m3u8|ts}`
     * - `https://host/live/{user}/{pass}/{channelId}.{m3u8|ts}`
     */
    private val TOKEN_LIVE_REGEX = Regex("""^(https?://[^/]+)/live/([^/?#]+)/([^/?#.]+)\.(m3u8|ts)(?:\?.*)?$""", RegexOption.IGNORE_CASE)
    private val XTREAM_LIVE_REGEX = Regex("""^(https?://[^/]+)/live/([^/?#]+)/([^/?#]+)/([^/?#.]+)\.(m3u8|ts)(?:\?.*)?$""", RegexOption.IGNORE_CASE)

    data class LiveUrlParts(
        val baseUrl: String,
        val token: String?,
        val username: String?,
        val password: String?,
        val channelId: String,
        val ext: String,
    )

    private val PRIVATE_HOST_REGEX = Regex(
        """^(localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(?:1[6-9]|2\d|3[0-1])\.\d+\.\d+|[^/:]+\.local)(:\d+)?(/.*)?$""",
        RegexOption.IGNORE_CASE,
    )

    fun normalizeBaseUrl(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
            val scheme = if (PRIVATE_HOST_REGEX.matches(s)) "http://" else "https://"
            s = "$scheme$s"
        }
        return s.trimEnd('/')
    }

    /** Returns true when [raw] normalizes to a valid http(s) origin with a non-empty host. */
    fun isValidBaseUrl(raw: String): Boolean {
        val norm = normalizeBaseUrl(raw)
        if (norm.isBlank() || norm.any { it.isWhitespace() }) return false
        val uri = runCatching { java.net.URI(norm) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    /** Rewrites a StreamForge URL's scheme+authority from [oldBaseUrl] (or any origin) to [newBaseUrl]. */
    fun replaceOrigin(url: String, oldBaseUrl: String, newBaseUrl: String): String {
        val newNorm = normalizeBaseUrl(newBaseUrl)
        if (newNorm.isBlank() || url.isBlank()) return url
        val oldNorm = normalizeBaseUrl(oldBaseUrl)
        if (oldNorm.isNotBlank() && url.startsWith(oldNorm, ignoreCase = true)) {
            val rest = url.substring(oldNorm.length)
            if (rest.isEmpty() || rest.startsWith("/") || rest.startsWith("?")) {
                return newNorm + rest
            }
        }
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return url
        val pathStart = url.indexOf('/', schemeEnd + 3)
        return if (pathStart < 0) newNorm else newNorm + url.substring(pathStart)
    }

    fun wsBaseUrl(httpBaseUrl: String): String {
        val norm = normalizeBaseUrl(httpBaseUrl)
        return when {
            norm.startsWith("https://", ignoreCase = true) -> "wss://" + norm.substring(8)
            norm.startsWith("http://", ignoreCase = true) -> "ws://" + norm.substring(7)
            else -> "wss://$norm"
        }
    }

    fun pairRequestUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}/api/v1/devices/pair/request"

    fun pairSubscribeWsUrl(baseUrl: String, pin: String, secret: String): String =
        "${wsBaseUrl(baseUrl)}/api/v1/devices/pair/subscribe?pin=${enc(pin)}&secret=${enc(secret)}"

    fun pairStatusUrl(baseUrl: String, pin: String, secret: String): String =
        "${normalizeBaseUrl(baseUrl)}/api/v1/devices/pair/status?pin=${enc(pin)}&secret=${enc(secret)}"

    fun deviceMeUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}/api/v1/devices/me"

    fun favoritesUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}/api/v1/devices/me/favorites"

    fun verifyPinUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl)}/api/v1/tv/verify-pin"

    fun epgGuideUrl(
        baseUrl: String,
        token: String,
        limit: Int = 150,
        offset: Int = 0,
        includeMeta: Boolean = true,
        group: String? = null,
        search: String? = null,
        favoritesOnly: Boolean = false,
    ): String = buildString {
        append(normalizeBaseUrl(baseUrl))
        append("/api/v1/tv/epg-guide?token=").append(enc(token))
        append("&limit=").append(limit)
        append("&offset=").append(offset)
        if (includeMeta) append("&includeMeta=1")
        if (!group.isNullOrBlank()) append("&group=").append(enc(group))
        if (!search.isNullOrBlank()) append("&search=").append(enc(search))
        if (favoritesOnly) append("&favoritesOnly=1")
    }

    /** Formats a 6-digit PIN as `849-201` for TV display. */
    fun formatPinDisplay(pin: String): String {
        val clean = pin.trim()
        return if (clean.length == 6) "${clean.substring(0, 3)}-${clean.substring(3)}" else clean
    }

    fun parseLiveUrl(url: String): LiveUrlParts? {
        TOKEN_LIVE_REGEX.find(url)?.let { m ->
            val (base, token, channelId, ext) = m.destructured
            return LiveUrlParts(base, token = token, username = null, password = null, channelId = channelId, ext = ext.lowercase(Locale.ROOT))
        }
        XTREAM_LIVE_REGEX.find(url)?.let { m ->
            val (base, user, pass, channelId, ext) = m.destructured
            return LiveUrlParts(base, token = null, username = user, password = pass, channelId = channelId, ext = ext.lowercase(Locale.ROOT))
        }
        return null
    }

    fun extractChannelId(liveUrl: String): String? = parseLiveUrl(liveUrl)?.channelId

    fun extractToken(liveUrl: String): String? = parseLiveUrl(liveUrl)?.token

    fun isStreamForgeTokenLiveUrl(url: String): Boolean = TOKEN_LIVE_REGEX.matches(url)

    /**
     * Appends or replaces query parameters (`backup`, `strict`, `proxy`) on a live stream URL cleanly.
     */
    fun withStreamParams(
        url: String,
        backupId: String? = null,
        strict: Boolean = false,
        proxy: Boolean = false,
    ): String {
        val base = url.substringBefore('?')
        val existing = parseQuery(url.substringAfter('?', ""))
        if (backupId != null) {
            existing["backup"] = backupId
        }
        if (strict) {
            existing["strict"] = "1"
        } else if (backupId == "auto") {
            existing.remove("strict")
        }
        if (proxy) {
            existing["proxy"] = "1"
        }
        if (existing.isEmpty()) return base
        return base + "?" + existing.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
    }

    /**
     * Dedicated StreamForge Timeshift endpoint using UTC `start=YYYY-MM-DD:HH-mm` and integer `duration` (minutes).
     */
    fun timeshiftUrl(
        baseUrl: String,
        playlistToken: String,
        channelId: String,
        startMs: Long,
        endMs: Long,
    ): String {
        val start = formatTimeshiftStartUtc(startMs)
        val durationMin = durationMinutes(startMs, endMs)
        return "${normalizeBaseUrl(baseUrl)}/streaming/timeshift.php" +
            "?token=${enc(playlistToken)}&stream=${enc(channelId)}&start=$start&duration=$durationMin"
    }

    /**
     * Dedicated StreamForge Timeshift endpoint using `utc` + `lutc` query parameters (great for seeking).
     */
    fun timeshiftUtcUrl(
        baseUrl: String,
        playlistToken: String,
        channelId: String,
        startMs: Long,
        nowMs: Long,
    ): String {
        val utc = startMs / 1000L
        val lutc = nowMs / 1000L
        return "${normalizeBaseUrl(baseUrl)}/streaming/timeshift.php" +
            "?token=${enc(playlistToken)}&stream=${enc(channelId)}&utc=$utc&lutc=$lutc"
    }

    /** Dedicated StreamForge Timeshift endpoint using Xtream credentials instead of playlist token. */
    fun xtreamTimeshiftUrl(
        baseUrl: String,
        username: String,
        password: String,
        channelId: String,
        startMs: Long,
        endMs: Long,
    ): String {
        val start = formatTimeshiftStartUtc(startMs)
        val durationMin = durationMinutes(startMs, endMs)
        return "${normalizeBaseUrl(baseUrl)}/streaming/timeshift.php" +
            "?username=${enc(username)}&password=${enc(password)}&stream=${enc(channelId)}&start=$start&duration=$durationMin"
    }

    /**
     * Live endpoint UTC catch-up URL, with optional explicit backup selection (`backup=...&strict=1`).
     */
    fun liveCatchupUrl(
        liveUrl: String,
        startMs: Long,
        nowMs: Long,
        backupId: String? = null,
        strict: Boolean = false,
    ): String {
        val base = liveUrl.substringBefore('?')
        val params = parseQuery(liveUrl.substringAfter('?', ""))
        params["utc"] = (startMs / 1000L).toString()
        params["lutc"] = (nowMs / 1000L).toString()
        if (backupId != null) params["backup"] = backupId
        if (strict) params["strict"] = "1"
        return base + "?" + params.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
    }

    /** Formats epoch ms as UTC `YYYY-MM-DD:HH-mm`. */
    fun formatTimeshiftStartUtc(epochMs: Long): String {
        val cal = Calendar.getInstance(UTC, Locale.ROOT).apply { timeInMillis = epochMs }
        return String.format(
            Locale.ROOT,
            "%04d-%02d-%02d:%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
        )
    }

    /** Integer programme duration in minutes, minimum 1, ceiling-rounded. */
    fun durationMinutes(startMs: Long, endMs: Long): Int {
        val diff = (endMs - startMs).coerceAtLeast(0L)
        val ceilMin = ((diff + 59_999L) / 60_000L).toInt()
        return maxOf(1, ceilMin)
    }

    /**
     * Ensures StreamForge `xmltv.php` URLs request gzipped XMLTV via `&format=gz` unless already set
     * or already pointing to `.xml.gz`.
     */
    fun preferGzippedEpgUrl(epgUrl: String): String {
        if (epgUrl.contains(".xml.gz", ignoreCase = true) || epgUrl.contains("format=gz", ignoreCase = true)) {
            return epgUrl
        }
        if (epgUrl.contains("/xmltv.php", ignoreCase = true)) {
            return epgUrl + (if ('?' in epgUrl) "&" else "?") + "format=gz"
        }
        return epgUrl
    }

    /** Rewrites a channel's live URL token in-place when StreamForge rotates a playlist token. */
    fun rewriteTokenInLiveUrl(url: String, oldToken: String, newToken: String): String {
        if (oldToken.isBlank() || newToken.isBlank() || oldToken == newToken) return url
        return url.replace("/live/$oldToken/", "/live/$newToken/")
            .replace("token=$oldToken", "token=$newToken")
    }

    /** Parses ISO-8601 UTC timestamp (`2026-12-28T03:05:00.000Z` or `2026-12-28T03:05:00Z`) without java.time. */
    fun parseIsoUtcMs(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        val s = iso.trim()
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd HH:mm:ss",
        )
        // Normalize trailing +00:00 -> +0000 for SimpleDateFormat on Android 7 (API 24).
        val normalized = s.replace(Regex("""([+-]\d{2}):(\d{2})$"""), "$1$2")
        for (p in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(p, Locale.ROOT).apply {
                    timeZone = UTC
                    isLenient = false
                }.parse(normalized)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun parseQuery(query: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (query.isBlank()) return out
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq < 0) {
                out[ActiveStreamParser.percentDecodeUtf8(pair)] = ""
            } else {
                val k = ActiveStreamParser.percentDecodeUtf8(pair.substring(0, eq))
                val v = ActiveStreamParser.percentDecodeUtf8(pair.substring(eq + 1))
                out[k] = v
            }
        }
        return out
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
