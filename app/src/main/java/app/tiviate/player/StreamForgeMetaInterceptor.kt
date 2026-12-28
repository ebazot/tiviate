package app.tiviate.player

import app.tiviate.core.streamforge.ActiveStreamInfo
import app.tiviate.core.streamforge.ActiveStreamParser
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Captures StreamForge active-stream visibility metadata from BOTH:
 * 1. HTTP `X-Stream-*` response headers (via [headerInterceptor] added as a network interceptor so
 *    both `302` redirects in DIRECT mode and `200` responses in PROXY mode are inspected)
 * 2. `#EXT-X-ACTIVE-STREAM:...` HLS manifest directives (via [manifestInterceptor] added as an
 *    application interceptor that peeks at the first 4 KB of `.m3u8` responses without consuming the body)
 *
 * Also reports HTTP 401/403 responses on StreamForge stream/timeshift URLs so the player can trigger
 * transparent token-rotation recovery via `GET /api/v1/devices/me`.
 */
internal class StreamForgeMetaInterceptor(
    private val onActiveStream: (ActiveStreamInfo) -> Unit,
    private val onAuthError: (Int, String) -> Unit = { _, _ -> },
) {
    /** Network interceptor: sees 302 redirect headers (DIRECT mode) as well as 200 headers (PROXY mode). */
    val headerInterceptor: Interceptor = Interceptor { chain ->
        val req = chain.request()
        val response = chain.proceed(req)
        extractHeaders(response)?.let(onActiveStream)
        if (response.code == 401 || response.code == 403) {
            onAuthError(response.code, req.url.toString())
        }
        response
    }

    /** Application interceptor: fallback parser for `#EXT-X-ACTIVE-STREAM` in proxied HLS manifests. */
    val manifestInterceptor: Interceptor = Interceptor { chain ->
        val req = chain.request()
        val response = chain.proceed(req)
        if (!response.isSuccessful) return@Interceptor response
        val headerInfo = extractHeaders(response)
        if (headerInfo != null) {
            onActiveStream(headerInfo)
            return@Interceptor response
        }
        val path = response.request.url.encodedPath
        val contentType = response.header("Content-Type").orEmpty()
        val looksLikeHls = path.endsWith(".m3u8", ignoreCase = true) ||
            contentType.contains("mpegurl", ignoreCase = true)
        if (looksLikeHls) {
            val preview = runCatching { response.peekBody(MANIFEST_PEEK_BYTES).string() }.getOrNull()
            if (!preview.isNullOrBlank()) {
                ActiveStreamParser.fromHlsManifest(preview)?.let(onActiveStream)
            }
        }
        response
    }

    private fun extractHeaders(response: Response): ActiveStreamInfo? {
        val map = LinkedHashMap<String, String>()
        val names = response.headers.names()
        for (name in names) {
            if (name.startsWith("X-Stream-", ignoreCase = true)) {
                response.header(name)?.let { map[name] = it }
            }
        }
        return if (map.isEmpty()) null else ActiveStreamParser.fromHeaders(map)
    }

    companion object {
        private const val MANIFEST_PEEK_BYTES = 4096L
    }
}
