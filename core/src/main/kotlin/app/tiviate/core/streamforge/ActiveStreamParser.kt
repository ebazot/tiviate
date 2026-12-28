package app.tiviate.core.streamforge

import java.net.URLDecoder

/**
 * Decodes runtime active-stream visibility metadata from either:
 * 1. HTTP `X-Stream-*` response headers (on both 302 redirects in DIRECT mode and 200 responses in PROXY mode)
 * 2. HLS manifest `#EXT-X-ACTIVE-STREAM:...` directive fallback (typically line 2 of proxied HLS manifests)
 */
object ActiveStreamParser {

    /**
     * Percent-decodes UTF-8 values from `X-Stream-Provider`, `X-Stream-Name`, and `X-Stream-Failover-Reason`
     * without corrupting literal `+` signs into spaces.
     */
    fun percentDecodeUtf8(raw: String): String =
        runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)

    /** Parses `X-Stream-*` HTTP response headers (case-insensitive). Returns null if no StreamForge headers are present. */
    fun fromHeaders(headers: Map<String, String>): ActiveStreamInfo? {
        if (headers.isEmpty()) return null
        val lower = HashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            lower[k.trim().lowercase()] = v.trim()
        }
        val channelId = lower["x-stream-channel-id"]?.ifBlank { null }
        val activeId = lower["x-stream-active-id"]?.ifBlank { null }
        val role = lower["x-stream-role"]?.ifBlank { null }
        val priorityStr = lower["x-stream-priority"]?.ifBlank { null }
        val provider = lower["x-stream-provider"]?.ifBlank { null }?.let(::percentDecodeUtf8)
        val name = lower["x-stream-name"]?.ifBlank { null }?.let(::percentDecodeUtf8)
        val format = lower["x-stream-format"]?.ifBlank { null }
        val failover = lower["x-stream-failover"]?.ifBlank { null }
        val failoverReason = lower["x-stream-failover-reason"]?.ifBlank { null }?.let(::percentDecodeUtf8)

        if (channelId == null && activeId == null && role == null && provider == null && name == null) {
            return null
        }

        val priority = priorityStr?.toIntOrNull() ?: if (role.equals(ActiveStreamInfo.ROLE_BACKUP, ignoreCase = true)) 1 else 0
        val resolvedRole = role?.lowercase() ?: if (priority > 0) ActiveStreamInfo.ROLE_BACKUP else ActiveStreamInfo.ROLE_PRIMARY

        return ActiveStreamInfo(
            channelId = channelId,
            activeId = activeId,
            role = resolvedRole,
            priority = priority,
            provider = provider,
            name = name,
            format = format?.uppercase(),
            failover = failover?.lowercase(),
            failoverReason = failoverReason,
        )
    }

    /**
     * Parses `#EXT-X-ACTIVE-STREAM:ROLE="backup",PRIORITY=1,ID="ch_b1",PROVIDER="...",NAME="...",FORMAT="HLS",FAILOVER="pre-route"`
     * from an HLS manifest body.
     */
    fun fromHlsManifest(manifestText: String): ActiveStreamInfo? {
        for (rawLine in manifestText.lineSequence()) {
            val line = rawLine.trim()
            if (!line.startsWith(ACTIVE_STREAM_PREFIX)) continue
            val attrs = Rfc8216Attributes.parse(line.removePrefix(ACTIVE_STREAM_PREFIX))
            val role = attrs["ROLE"]?.ifBlank { null }?.lowercase()
            val priority = attrs["PRIORITY"]?.toIntOrNull() ?: if (role == ActiveStreamInfo.ROLE_BACKUP) 1 else 0
            val activeId = attrs["ID"]?.ifBlank { null }
            val provider = attrs["PROVIDER"]?.ifBlank { null }
            val name = attrs["NAME"]?.ifBlank { null }
            val format = attrs["FORMAT"]?.ifBlank { null }?.uppercase()
            val failover = attrs["FAILOVER"]?.ifBlank { null }?.lowercase()
            val failoverReason = attrs["REASON"]?.ifBlank { null } ?: attrs["FAILOVER-REASON"]?.ifBlank { null }
            val channelId = attrs["CHANNEL-ID"]?.ifBlank { null }
            return ActiveStreamInfo(
                channelId = channelId,
                activeId = activeId,
                role = role ?: if (priority > 0) ActiveStreamInfo.ROLE_BACKUP else ActiveStreamInfo.ROLE_PRIMARY,
                priority = priority,
                provider = provider,
                name = name,
                format = format,
                failover = failover,
                failoverReason = failoverReason,
            )
        }
        return null
    }

    /** Formats a human-readable OSD badge text respecting `backupVisibility`. */
    fun formatOsdBadge(info: ActiveStreamInfo, backupVisibility: String? = StreamForgePlaylist.VISIBILITY_FULL): String {
        val showProvider = !backupVisibility.equals(StreamForgePlaylist.VISIBILITY_HIDDEN, ignoreCase = true)
        val provider = if (showProvider) info.provider?.takeIf { it.isNotBlank() } else null
        val roleLabel = if (info.isBackup) "BACKUP #${info.priority.coerceAtLeast(1)}" else "PRIMARY"
        val head = listOfNotNull(roleLabel, provider).joinToString(" • ")
        val namePart = info.name?.takeIf { it.isNotBlank() }
        val fmtPart = info.format?.takeIf { it.isNotBlank() }?.let { if (it == "MPEGTS") "TS" else it }
        return buildString {
            append(head)
            if (namePart != null) append(" — ").append(namePart)
            if (fmtPart != null) append(" (").append(fmtPart).append(")")
        }
    }

    private const val ACTIVE_STREAM_PREFIX = "#EXT-X-ACTIVE-STREAM:"
}
