package app.tiviate.core.xtream

data class XtreamCredentials(val server: String, val username: String, val password: String)

data class XtreamAccount(
    val status: String?,
    val expiresAtMs: Long?,
    val maxConnections: Int?,
    val activeConnections: Int?,
    val authorized: Boolean,
    val allowedFormats: List<String>,
    /** server_info.timezone, e.g. "Europe/London": catch-up links use the server's local time. */
    val timezone: String? = null,
    /** StreamForge `server_info.extensions.stream_backups.version` (>= 1 when supported). */
    val streamBackupsVersion: Int = 0,
)

data class XtreamCategory(val id: String, val name: String)

data class XtreamLiveStream(
    val streamId: Long,
    val num: Int?,
    val name: String,
    val icon: String?,
    val epgChannelId: String?,
    val categoryId: String?,
    val tvArchive: Boolean,
    val tvArchiveDays: Int?,
    /** The stream's other groups (category_ids besides [categoryId]): it is listed in each of them too. */
    val otherCategoryIds: List<String> = emptyList(),
    /** Optional StreamForge additive live stream metadata. */
    val streamProvider: String? = null,
    val streamSourceName: String? = null,
    val streamFormat: String? = null,
    val streamStatus: String? = null,
    val backupCount: Int = 0,
)
