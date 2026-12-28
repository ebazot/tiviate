package app.tiviate.core.streamforge

/** Primary stream metadata emitted by `#EXT-X-STREAM-META` or Xtream `get_stream_backups`. */
data class StreamMeta(
    val id: String? = null,
    val provider: String? = null,
    val name: String? = null,
    val format: String? = null,
    val status: String? = null,
    val latencyMs: Int? = null,
    val isSaturated: Boolean = false,
)

/** One ordered backup stream emitted by `#EXT-X-BACKUP-STREAM` or Xtream `get_stream_backups`. */
data class BackupStream(
    val priority: Int,
    val id: String,
    val provider: String? = null,
    val name: String? = null,
    val format: String? = null,
    val status: String? = null,
    val latencyMs: Int? = null,
    val uri: String,
    val isSaturated: Boolean = false,
)

/** Runtime active-stream information decoded from `X-Stream-*` headers or `#EXT-X-ACTIVE-STREAM`. */
data class ActiveStreamInfo(
    val channelId: String? = null,
    val activeId: String? = null,
    val role: String = ROLE_PRIMARY,
    val priority: Int = 0,
    val provider: String? = null,
    val name: String? = null,
    val format: String? = null,
    val failover: String? = null,
    val failoverReason: String? = null,
) {
    val isBackup: Boolean get() = role.equals(ROLE_BACKUP, ignoreCase = true) || priority > 0
    val isAutomaticFailover: Boolean get() = failover.equals("pre-route", ignoreCase = true) || failover.equals("runtime", ignoreCase = true)

    companion object {
        const val ROLE_PRIMARY = "primary"
        const val ROLE_BACKUP = "backup"
    }
}

/** Response from `POST /api/v1/devices/pair/request`. */
data class PairingChallenge(
    val pairingPin: String,
    val pairingSecret: String,
    val expiresAtIso: String,
    val expiresAtMs: Long,
)

/** One playlist assigned to a StreamForge device. Always keyed locally by stable [id]. */
data class StreamForgePlaylist(
    val id: String,
    val name: String,
    val token: String,
    val isActive: Boolean,
    val isPrimary: Boolean,
    val displayOrder: Int,
    val outputMode: String = OUTPUT_PROXY,
    val backupVisibility: String = VISIBILITY_FULL,
    val pinProtected: Boolean = false,
    val playlistUrl: String? = null,
    val epgUrl: String? = null,
    val guideUrl: String? = null,
) {
    val isPlayable: Boolean get() = isActive && token.isNotBlank()

    fun resolvedPlaylistUrl(baseUrl: String): String? {
        if (!playlistUrl.isNullOrBlank()) return playlistUrl
        if (token.isBlank()) return null
        return "${StreamForgeUrls.normalizeBaseUrl(baseUrl)}/get.php?token=$token"
    }

    fun resolvedEpgUrl(baseUrl: String): String? {
        if (!epgUrl.isNullOrBlank()) return epgUrl
        if (token.isBlank()) return null
        return "${StreamForgeUrls.normalizeBaseUrl(baseUrl)}/xmltv.php?token=$token"
    }

    fun resolvedGuideUrl(baseUrl: String): String? {
        if (!guideUrl.isNullOrBlank()) return guideUrl
        if (token.isBlank()) return null
        return "${StreamForgeUrls.normalizeBaseUrl(baseUrl)}/api/v1/tv/epg-guide?token=$token"
    }

    companion object {
        const val OUTPUT_PROXY = "PROXY"
        const val OUTPUT_DIRECT = "DIRECT"
        const val VISIBILITY_FULL = "FULL"
        const val VISIBILITY_STREAM_ONLY = "STREAM_ONLY"
        const val VISIBILITY_HIDDEN = "HIDDEN"
    }
}

/** Confirmation pushed via WebSocket `DEVICE_PAIRED` or returned once by `GET /api/v1/devices/pair/status`. */
data class PairingConfirmation(
    val deviceId: String,
    val deviceJwt: String,
    val playlistToken: String?,
    val playlistName: String?,
    val status: String?,
    val playlists: List<StreamForgePlaylist>,
)

/** Normalized response from `GET /api/v1/devices/me`. */
data class DeviceMeResponse(
    val deviceId: String,
    val deviceName: String?,
    val deviceType: String?,
    val isPaired: Boolean,
    val playlists: List<StreamForgePlaylist>,
    val updatedAt: String?,
) {
    /** Active playlists with a non-empty token, sorted by displayOrder ascending (primary preferred when selecting default). */
    val activePlaylists: List<StreamForgePlaylist>
        get() = playlists.filter { it.isPlayable }

    /** Best default playlist: active primary first, otherwise first active playable playlist. */
    val defaultPlaylist: StreamForgePlaylist?
        get() = activePlaylists.firstOrNull { it.isPrimary } ?: activePlaylists.firstOrNull()
}

/** Result of `POST /api/v1/tv/verify-pin`. */
data class PinVerifyResponse(
    val valid: Boolean,
    val pinProtected: Boolean,
    val error: String? = null,
)

/** Windowed JSON guide programme from `/api/v1/tv/epg-guide`. */
data class EpgGuideProgramme(
    val title: String,
    val description: String?,
    val startMs: Long,
    val stopMs: Long,
    val category: String? = null,
)

/** Windowed JSON guide channel item from `/api/v1/tv/epg-guide`. */
data class EpgGuideItem(
    val id: String,
    val name: String,
    val sourceStreamName: String?,
    val providerName: String?,
    val logo: String?,
    val group: String?,
    val streamUrl: String?,
    val streamFormat: String?,
    val isAvailable: Boolean,
    val latencyMs: Int?,
    val isHttpUpstream: Boolean,
    val epgId: String?,
    val isFavorite: Boolean,
    val backups: List<BackupStream>,
    val programmes: List<EpgGuideProgramme>,
)

/** Windowed JSON guide response from `/api/v1/tv/epg-guide`. */
data class EpgGuideResponse(
    val items: List<EpgGuideItem>,
    val groups: List<String>,
    val total: Int,
    val favoritesCount: Int,
    val hasMore: Boolean,
    val outputMode: String?,
    val backupVisibility: String?,
    val pinProtected: Boolean,
)

/** Fresh health + stream list returned by Xtream `action=get_stream_backups`. */
data class XtreamBackupInfo(
    val streamId: String,
    val backupVisibility: String?,
    val primary: StreamMeta?,
    val backups: List<BackupStream>,
)

/** EPG entry from Xtream `get_short_epg` or `get_simple_data_table` (UTF-8 decoded from Base64). */
data class XtreamEpgListing(
    val id: String?,
    val epgId: String?,
    val title: String,
    val description: String?,
    val startMs: Long,
    val stopMs: Long,
    val hasArchive: Boolean = false,
)
