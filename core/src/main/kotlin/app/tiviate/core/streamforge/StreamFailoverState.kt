package app.tiviate.core.streamforge

/**
 * Bounded per-playback-attempt failover state machine for StreamForge primary + backup stacks.
 *
 * - Initial automatic playback opens the primary URL without `strict=1` so the server can apply
 *   pre-route or runtime failover immediately.
 * - If `outputMode == "DIRECT"` fails with a redirect/CORS/upstream error, tries `&proxy=1` once
 *   before failing over to a backup.
 * - Manual selection or client failover steps append `&strict=1` so failures return hard errors
 *   and advance deterministically through untested backups (preferring healthy, non-saturated ones
 *   in `priority` order).
 * - Never loops infinitely: tracks `failedStreamIds` and stops once all candidates are exhausted.
 */
class StreamFailoverState {

    data class Candidate(
        val key: String,
        val url: String,
        val role: String,
        val priority: Int,
        val provider: String?,
        val name: String?,
        val format: String?,
        val isManual: Boolean = false,
        val isProxyFallback: Boolean = false,
    )

    private var channelKey: String? = null
    private var primaryUrl: String? = null
    private var primaryMeta: StreamMeta? = null
    private var backups: List<BackupStream> = emptyList()
    private var outputMode: String = StreamForgePlaylist.OUTPUT_PROXY

    private val _failedStreamIds = LinkedHashSet<String>()
    val failedStreamIds: Set<String> get() = _failedStreamIds

    var currentKey: String = KEY_PRIMARY
        private set

    var currentUrl: String? = null
        private set

    private var triedProxyFallback: Boolean = false

    /** Resets failover state for a new channel tune or manual user retry. */
    fun reset(
        channelKey: String,
        primaryUrl: String,
        primaryMeta: StreamMeta?,
        backups: List<BackupStream>,
        outputMode: String = StreamForgePlaylist.OUTPUT_PROXY,
    ): Candidate {
        this.channelKey = channelKey
        this.primaryUrl = primaryUrl
        this.primaryMeta = primaryMeta
        this.backups = backups.sortedBy { it.priority }
        this.outputMode = outputMode
        this._failedStreamIds.clear()
        this.currentKey = KEY_PRIMARY
        this.currentUrl = primaryUrl
        this.triedProxyFallback = false
        return Candidate(
            key = KEY_PRIMARY,
            url = primaryUrl,
            role = ActiveStreamInfo.ROLE_PRIMARY,
            priority = 0,
            provider = primaryMeta?.provider,
            name = primaryMeta?.name,
            format = primaryMeta?.format ?: inferFormatFromUrl(primaryUrl),
            isManual = false,
        )
    }

    /** Updates live backup health (e.g. from Xtream `get_stream_backups`) without clearing failed keys. */
    fun updateHealth(primary: StreamMeta?, freshBackups: List<BackupStream>) {
        if (primary != null) primaryMeta = primary
        if (freshBackups.isNotEmpty()) backups = freshBackups.sortedBy { it.priority }
    }

    /**
     * Manual stream pick from the in-player Stream Switcher. Always appends `strict=1` so the exact
     * selected stream is requested. Resets the failed set so user retries are never blocked.
     */
    fun selectManual(key: String): Candidate? {
        val pUrl = primaryUrl ?: return null
        _failedStreamIds.clear()
        triedProxyFallback = false
        if (key == KEY_PRIMARY) {
            val url = StreamForgeUrls.withStreamParams(pUrl, backupId = "primary", strict = true)
            currentKey = KEY_PRIMARY
            currentUrl = url
            return Candidate(
                key = KEY_PRIMARY,
                url = url,
                role = ActiveStreamInfo.ROLE_PRIMARY,
                priority = 0,
                provider = primaryMeta?.provider,
                name = primaryMeta?.name,
                format = primaryMeta?.format ?: inferFormatFromUrl(url),
                isManual = true,
            )
        }
        val b = backups.firstOrNull { it.id == key } ?: return null
        val url = StreamForgeUrls.withStreamParams(b.uri, strict = true)
        currentKey = b.id
        currentUrl = url
        return Candidate(
            key = b.id,
            url = url,
            role = ActiveStreamInfo.ROLE_BACKUP,
            priority = b.priority,
            provider = b.provider,
            name = b.name,
            format = b.format ?: inferFormatFromUrl(url),
            isManual = true,
        )
    }

    /**
     * Advances to the next candidate after a fatal playback error on the active stream.
     * Returns `null` once all candidates have been tried (never loops).
     */
    fun nextAfterFailure(allowProxyFallback: Boolean = false): Candidate? {
        val activeUrl = currentUrl ?: primaryUrl ?: return null
        if (allowProxyFallback &&
            outputMode.equals(StreamForgePlaylist.OUTPUT_DIRECT, ignoreCase = true) &&
            !triedProxyFallback
        ) {
            triedProxyFallback = true
            val proxiedUrl = StreamForgeUrls.withStreamParams(activeUrl, proxy = true)
            currentUrl = proxiedUrl
            val isPrimary = currentKey == KEY_PRIMARY
            val backup = if (isPrimary) null else backups.firstOrNull { it.id == currentKey }
            return Candidate(
                key = currentKey,
                url = proxiedUrl,
                role = if (isPrimary) ActiveStreamInfo.ROLE_PRIMARY else ActiveStreamInfo.ROLE_BACKUP,
                priority = backup?.priority ?: 0,
                provider = if (isPrimary) primaryMeta?.provider else backup?.provider,
                name = if (isPrimary) primaryMeta?.name else backup?.name,
                format = (if (isPrimary) primaryMeta?.format else backup?.format) ?: inferFormatFromUrl(proxiedUrl),
                isManual = false,
                isProxyFallback = true,
            )
        }

        _failedStreamIds += currentKey

        val remaining = backups.filter { it.id !in _failedStreamIds }
        // Prefer healthy, non-saturated backups first, then remaining untested backups, ordered by priority ascending.
        val next = remaining
            .sortedWith(
                compareBy<BackupStream>(
                    { it.status.equals("OFFLINE", ignoreCase = true) },
                    { it.isSaturated },
                    { it.status.equals("DEGRADED", ignoreCase = true) },
                    { it.priority },
                ),
            )
            .firstOrNull()

        if (next != null) {
            val strictUrl = StreamForgeUrls.withStreamParams(next.uri, strict = true)
            currentKey = next.id
            currentUrl = strictUrl
            return Candidate(
                key = next.id,
                url = strictUrl,
                role = ActiveStreamInfo.ROLE_BACKUP,
                priority = next.priority,
                provider = next.provider,
                name = next.name,
                format = next.format ?: inferFormatFromUrl(strictUrl),
                isManual = false,
            )
        }

        // If user manually started on a backup and primary wasn't tried yet, try primary once with strict=1.
        val pUrl = primaryUrl
        if (KEY_PRIMARY !in _failedStreamIds && pUrl != null) {
            val strictUrl = StreamForgeUrls.withStreamParams(pUrl, backupId = "primary", strict = true)
            currentKey = KEY_PRIMARY
            currentUrl = strictUrl
            return Candidate(
                key = KEY_PRIMARY,
                url = strictUrl,
                role = ActiveStreamInfo.ROLE_PRIMARY,
                priority = 0,
                provider = primaryMeta?.provider,
                name = primaryMeta?.name,
                format = primaryMeta?.format ?: inferFormatFromUrl(strictUrl),
                isManual = false,
            )
        }

        return null
    }

    fun hasBackups(): Boolean = backups.isNotEmpty()

    companion object {
        const val KEY_PRIMARY = "primary"

        fun inferFormatFromUrl(url: String): String? {
            val path = url.substringBefore('?').lowercase()
            return when {
                path.endsWith(".m3u8") -> "HLS"
                path.endsWith(".ts") -> "MPEGTS"
                else -> null
            }
        }
    }
}
