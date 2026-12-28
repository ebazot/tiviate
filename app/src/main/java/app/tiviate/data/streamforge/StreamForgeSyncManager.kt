package app.tiviate.data.streamforge

import androidx.room.withTransaction
import app.tiviate.core.streamforge.StreamForgeJson
import app.tiviate.core.streamforge.StreamForgePlaylist
import app.tiviate.core.streamforge.StreamForgeUrls
import app.tiviate.data.SettingsStore
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.TiviateDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Orchestrates StreamForge zero-touch auto-updates, multi-playlist reconciliation (keyed strictly by
 * stable `playlist.id`), `401`/`403` token-rotation recovery, server-synced favorites, and parental PIN gates.
 */
class StreamForgeSyncManager(
    private val db: TiviateDatabase,
    private val store: StreamForgeStore,
    private val client: StreamForgeClient,
    private val settings: SettingsStore,
    private val syncPlaylistChannels: suspend (Long) -> Unit,
    private val syncPlaylistEpg: suspend (Long) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    sealed interface DeviceSyncOutcome {
        data class Synced(
            val activeCount: Int,
            val refreshedPlaylistIds: List<Long>,
            val defaultPlaylistId: Long?,
            val switchedActivePlaylistTo: Long? = null,
        ) : DeviceSyncOutcome
        data object Skipped : DeviceSyncOutcome
        data object Unpaired : DeviceSyncOutcome
        data class TransientFailure(val message: String) : DeviceSyncOutcome
    }

    /** Pending parental PIN challenge for a StreamForge `pinProtected` playlist. */
    data class PinChallenge(
        val playlist: PlaylistEntity,
        val onUnlocked: () -> Unit,
    )

    private val syncMutex = Mutex()
    private val recoveryMutex = Mutex()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing

    private val _unpairedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    /** Emitted ONLY when `GET /api/v1/devices/me` returns 401/403 (or user explicitly unpairs). */
    val unpairedEvents: SharedFlow<Unit> = _unpairedEvents

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notices: SharedFlow<String> = _notices

    val pinChallenge = MutableStateFlow<PinChallenge?>(null)

    @Volatile private var lastForegroundSyncMs = 0L
    @Volatile private var consecutiveFailures = 0
    @Volatile private var nextRetryAllowedAtMs = 0L
    private var periodicJob: Job? = null

    /** Reconciles playlists returned immediately from pairing confirmation into Room. */
    suspend fun applyPairedPlaylists(
        serverUrl: String,
        playlists: List<StreamForgePlaylist>,
    ): Long? = withContext(Dispatchers.IO) {
        val result = reconcilePlaylists(serverUrl, playlists)
        val activeId = result.defaultPlaylistId
        if (activeId != null) {
            settings.update { it.copy(activePlaylistId = activeId) }
        }
        store.updateSyncMeta(
            lastSyncAt = clock(),
            clearError = true,
            noActivePlaylists = result.activeCount == 0,
        )
        activeId
    }

    /**
     * Runs `GET /api/v1/devices/me`, reconciles assigned playlists by stable `playlist.id`, and
     * triggers conditional M3U8/EPG refreshes ONLY for playlists whose token rotated or became newly active
     * (or all active playlists when [refreshAllContent] is true).
     */
    suspend fun syncDevice(
        force: Boolean = false,
        refreshAllContent: Boolean = false,
        reason: String = "manual",
    ): DeviceSyncOutcome = withContext(Dispatchers.IO) {
        val cfg = store.current()
        if (!cfg.isPaired) return@withContext DeviceSyncOutcome.Skipped

        val now = clock()
        if (!force && now < nextRetryAllowedAtMs) return@withContext DeviceSyncOutcome.Skipped
        if (!force && reason == "foreground" && now - lastForegroundSyncMs < FOREGROUND_DEBOUNCE_MS) {
            return@withContext DeviceSyncOutcome.Skipped
        }

        syncMutex.withLock {
            val latestCfg = store.current()
            if (!latestCfg.isPaired) return@withLock DeviceSyncOutcome.Skipped
            _syncing.value = true
            try {
                if (reason == "foreground") lastForegroundSyncMs = clock()
                when (val res = client.fetchDeviceMe(latestCfg.serverUrl, latestCfg.deviceJwt)) {
                    is StreamForgeClient.DeviceMeResult.Unauthorized -> {
                        // ONLY clear deviceJwt and return to pairing on 401/403 from GET /api/v1/devices/me.
                        consecutiveFailures = 0
                        nextRetryAllowedAtMs = 0L
                        store.clearPairing()
                        _unpairedEvents.tryEmit(Unit)
                        DeviceSyncOutcome.Unpaired
                    }
                    is StreamForgeClient.DeviceMeResult.TransientError -> {
                        // Never unpair on network errors, timeouts, or 5xx; apply exponential backoff & retain cache.
                        consecutiveFailures++
                        val backoff = (INITIAL_BACKOFF_MS shl (consecutiveFailures - 1).coerceAtMost(6))
                            .coerceAtMost(MAX_BACKOFF_MS)
                        nextRetryAllowedAtMs = clock() + backoff
                        store.updateSyncMeta(error = res.message)
                        DeviceSyncOutcome.TransientFailure(res.message)
                    }
                    is StreamForgeClient.DeviceMeResult.Success -> {
                        consecutiveFailures = 0
                        nextRetryAllowedAtMs = 0L
                        val me = res.response
                        val rec = reconcilePlaylists(latestCfg.serverUrl, me.playlists)
                        store.updateSyncMeta(
                            deviceName = me.deviceName,
                            deviceType = me.deviceType,
                            lastSyncAt = clock(),
                            clearError = true,
                            noActivePlaylists = rec.activeCount == 0,
                        )
                        val toRefresh = if (refreshAllContent) rec.activeRoomIds else rec.changedRoomIds
                        for (roomId in toRefresh) {
                            runCatching { syncPlaylistChannels(roomId) }
                            runCatching { syncPlaylistEpg(roomId) }
                        }
                        DeviceSyncOutcome.Synced(
                            activeCount = rec.activeCount,
                            refreshedPlaylistIds = toRefresh,
                            defaultPlaylistId = rec.defaultPlaylistId,
                            switchedActivePlaylistTo = rec.switchedActiveTo,
                        )
                    }
                }
            } finally {
                _syncing.value = false
            }
        }
    }

    /**
     * Self-healing on `401`/`403` from `/get.php`, `/xmltv.php`, `/api/v1/tv/epg-guide`, `/live/...`,
     * or `/streaming/timeshift.php`. Calls `GET /api/v1/devices/me` BEFORE unpairing or showing an error:
     * - If `devices/me` returns a rotated token, updates stored URLs and returns `true` so caller retries once.
     * - If playlist became inactive/removed, switches to next active playlist and returns `false`.
     * - If `devices/me` itself returns `401`/`403`, clears `deviceJwt` and emits `unpairedEvents`.
     */
    suspend fun recoverFromAuthError(playlistId: Long): Boolean = recoveryMutex.withLock {
        val before = db.playlists().get(playlistId) ?: return@withLock false
        if (before.streamForgeId == null) return@withLock false
        val oldToken = before.streamForgeToken

        when (val outcome = syncDevice(force = true, refreshAllContent = false, reason = "auth_recovery")) {
            is DeviceSyncOutcome.Synced -> {
                val after = db.playlists().get(playlistId)
                when {
                    after == null || !after.enabled || after.streamForgeToken.isNullOrBlank() -> {
                        _notices.tryEmit("Playlist \"${before.name}\" is no longer active")
                        false
                    }
                    after.streamForgeToken != oldToken -> true
                    else -> true // token still valid / re-verified
                }
            }
            else -> false
        }
    }

    /**
     * Runs conditional M3U8 (`ETag`/`If-None-Match`) and XMLTV (`ETag`/`If-None-Match`) updates for
     * due StreamForge playlists according to user-configured intervals without interrupting playback.
     */
    suspend fun syncDuePlaylistsAndEpg(atStart: Boolean = false) = withContext(Dispatchers.IO) {
        val cfg = store.current()
        if (!cfg.isPaired || !cfg.autoUpdateEnabled) return@withContext
        val now = clock()
        val playlists = db.playlists().streamForgeAll().filter { it.enabled && !it.streamForgeToken.isNullOrBlank() }
        for (p in playlists) {
            val playlistDue = when {
                p.lastSyncAt == null -> true
                atStart && cfg.playlistSyncOnLaunch -> true
                cfg.playlistRefreshIntervalMin > 0 -> now - p.lastSyncAt >= cfg.playlistRefreshIntervalMin * 60_000L
                else -> false
            }
            if (playlistDue) {
                runCatching { syncPlaylistChannels(p.id) }
            }
            val autoEpg = db.epg().autoSource(p.id)
            val lastEpgAt = autoEpg?.lastSyncAt
            val epgDue = when {
                lastEpgAt == null -> true
                cfg.epgRefreshIntervalMin > 0 -> now - lastEpgAt >= cfg.epgRefreshIntervalMin * 60_000L
                else -> false
            }
            if (epgDue) {
                runCatching { syncPlaylistEpg(p.id) }
            }
        }
    }

    /** Starts the active-app periodic auto-update loop (default 15m device sync + conditional M3U8/EPG). */
    fun startPeriodicLoop(scope: CoroutineScope) {
        if (periodicJob?.isActive == true) return
        periodicJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val cfg = store.current()
                if (cfg.isPaired && cfg.autoUpdateEnabled) {
                    val now = clock()
                    val deviceDue = now - cfg.lastDeviceSyncAt >= cfg.deviceSyncIntervalMin.coerceAtLeast(1) * 60_000L
                    if (deviceDue) {
                        runCatching { syncDevice(force = false, reason = "periodic") }
                    }
                    runCatching { syncDuePlaylistsAndEpg(atStart = false) }
                }
                delay(LOOP_TICK_MS)
            }
        }
    }

    fun stopPeriodicLoop() {
        periodicJob?.cancel()
        periodicJob = null
    }

    /** Triggered on foreground resume (debounced to >= 60s between foreground syncs). */
    fun onForeground(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val cfg = store.current()
            if (!cfg.isPaired || !cfg.autoUpdateEnabled) return@launch
            syncDevice(force = false, reason = "foreground")
            syncDuePlaylistsAndEpg(atStart = false)
        }
    }

    /** Triggered on cold start. */
    fun onColdStart(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val cfg = store.current()
            if (!cfg.isPaired) return@launch
            syncDevice(force = true, reason = "cold_start")
            if (cfg.autoUpdateEnabled) {
                syncDuePlaylistsAndEpg(atStart = true)
            }
        }
    }

    /**
     * Server-synced favorites for StreamForge playlists (`POST /api/v1/devices/me/favorites`).
     * Returns `true` if server confirmed (or if channel isn't a StreamForge channel), `false` if caller should revert.
     */
    suspend fun syncFavorite(channel: ChannelEntity, isFavorite: Boolean): Boolean = withContext(Dispatchers.IO) {
        val playlist = db.playlists().get(channel.playlistId) ?: return@withContext true
        if (playlist.streamForgeId == null) return@withContext true
        val cfg = store.current()
        if (!cfg.isPaired) return@withContext true
        val sfChannelId = channel.streamForgeChannelId ?: StreamForgeUrls.extractChannelId(channel.streamUrl) ?: return@withContext true
        val token = playlist.streamForgeToken?.takeIf { it.isNotBlank() } ?: return@withContext false

        when (client.setFavorite(cfg.serverUrl, cfg.deviceJwt, token, sfChannelId, isFavorite)) {
            is StreamForgeClient.FavoriteResult.Success -> true
            is StreamForgeClient.FavoriteResult.Unauthorized -> {
                if (!recoverFromAuthError(playlist.id)) return@withContext false
                val refreshedCfg = store.current()
                val refreshedPlaylist = db.playlists().get(playlist.id) ?: return@withContext false
                val newToken = refreshedPlaylist.streamForgeToken?.takeIf { it.isNotBlank() } ?: return@withContext false
                client.setFavorite(refreshedCfg.serverUrl, refreshedCfg.deviceJwt, newToken, sfChannelId, isFavorite) is StreamForgeClient.FavoriteResult.Success
            }
            is StreamForgeClient.FavoriteResult.Error -> false
        }
    }

    /** Returns true if [playlist] is StreamForge PIN-protected and not yet unlocked in this session. */
    fun requiresPinGate(playlist: PlaylistEntity?): Boolean {
        val sfId = playlist?.streamForgeId ?: return false
        return playlist.streamForgePinProtected && !store.isPlaylistUnlocked(sfId)
    }

    /** Prompts for StreamForge playlist PIN if locked; runs [onUnlocked] immediately if not locked or already unlocked. */
    fun requestPinGateIfNeeded(playlist: PlaylistEntity, onUnlocked: () -> Unit): Boolean {
        if (!requiresPinGate(playlist)) return false
        pinChallenge.value = PinChallenge(playlist, onUnlocked)
        return true
    }

    /** Verifies entered PIN against `POST /api/v1/tv/verify-pin` (with 401 token-rotation retry). */
    suspend fun verifyPlaylistPin(playlist: PlaylistEntity, pin: String): StreamForgeClient.PinVerifyResult = withContext(Dispatchers.IO) {
        val cfg = store.current()
        val sfId = playlist.streamForgeId ?: return@withContext StreamForgeClient.PinVerifyResult.Error("Not a StreamForge playlist")
        val token = playlist.streamForgeToken?.takeIf { it.isNotBlank() }
            ?: return@withContext StreamForgeClient.PinVerifyResult.Error("Playlist is not active")
        var result = client.verifyPin(cfg.serverUrl, token, pin)
        if (result is StreamForgeClient.PinVerifyResult.Unauthorized && recoverFromAuthError(playlist.id)) {
            val newToken = db.playlists().get(playlist.id)?.streamForgeToken?.takeIf { it.isNotBlank() }
            if (newToken != null) {
                result = client.verifyPin(store.current().serverUrl, newToken, pin)
            }
        }
        if (result is StreamForgeClient.PinVerifyResult.Valid) {
            store.markPlaylistUnlocked(sfId)
        }
        result
    }

    sealed interface HostUpdateOutcome {
        data class SavedUnpaired(val serverUrl: String) : HostUpdateOutcome
        data class UpdatedAndSynced(val serverUrl: String) : HostUpdateOutcome
        data class UpdatedSyncFailed(val serverUrl: String, val message: String) : HostUpdateOutcome
        data class InvalidHost(val message: String) : HostUpdateOutcome
        data object Unpaired : HostUpdateOutcome
    }

    /**
     * Configures or updates the StreamForge server host (`BASE_URL`).
     * - If unpaired, persists the normalized host so the pairing screen starts pre-filled.
     * - If already paired and the host changed, rewrites stored playlist, channel, backup, and
     *   auto-EPG origins atomically (preserving stable `playlist.id`, favorites, and history) and
     *   runs a `devices/me` sync against the new host.
     */
    suspend fun updateServerHost(rawHost: String): HostUpdateOutcome = withContext(Dispatchers.IO) {
        if (!StreamForgeUrls.isValidBaseUrl(rawHost)) {
            return@withContext HostUpdateOutcome.InvalidHost("Enter a valid StreamForge host (e.g. https://streamforge.example.com)")
        }
        val newHost = StreamForgeUrls.normalizeBaseUrl(rawHost)
        val cfg = store.current()
        val oldHost = cfg.serverUrl
        store.saveServerUrl(newHost)
        if (!cfg.isPaired) {
            return@withContext HostUpdateOutcome.SavedUnpaired(newHost)
        }
        if (!oldHost.equals(newHost, ignoreCase = true)) {
            db.withTransaction {
                val playlists = db.playlists().streamForgeAll()
                for (pl in playlists) {
                    val newUrl = pl.url?.let { StreamForgeUrls.replaceOrigin(it, oldHost, newHost) }
                    val newEpg = pl.epgUrl?.let { StreamForgeUrls.replaceOrigin(it, oldHost, newHost) }
                    val newDetectedEpg = pl.detectedEpgUrl?.let { StreamForgeUrls.replaceOrigin(it, oldHost, newHost) }
                    val newGuide = pl.streamForgeGuideUrl?.let { StreamForgeUrls.replaceOrigin(it, oldHost, newHost) }
                    db.playlists().update(
                        pl.copy(
                            url = newUrl,
                            epgUrl = newEpg,
                            detectedEpgUrl = newDetectedEpg,
                            streamForgeGuideUrl = newGuide,
                            playlistEtag = null,
                        ),
                    )
                    val channels = db.channels().allInPlaylist(pl.id)
                    for (ch in channels) {
                        val rewrittenStream = StreamForgeUrls.replaceOrigin(ch.streamUrl, oldHost, newHost)
                        val backups = ch.parsedBackups()
                        val rewrittenBackups = if (backups.isEmpty()) ch.backupsJson else {
                            StreamForgeJson.encodeBackups(
                                backups.map { b -> b.copy(uri = StreamForgeUrls.replaceOrigin(b.uri, oldHost, newHost)) },
                            )
                        }
                        if (rewrittenStream != ch.streamUrl || rewrittenBackups != ch.backupsJson) {
                            db.channels().updateStreamUrlsBlocking(ch.id, rewrittenStream, rewrittenBackups)
                        }
                    }
                    db.epg().autoSource(pl.id)?.let { src ->
                        db.epg().updateSource(
                            src.copy(
                                url = StreamForgeUrls.replaceOrigin(src.url, oldHost, newHost),
                                etag = null,
                            ),
                        )
                    }
                }
            }
        }
        when (val res = syncDevice(force = true, refreshAllContent = false, reason = "host_changed")) {
            is DeviceSyncOutcome.Synced -> HostUpdateOutcome.UpdatedAndSynced(newHost)
            is DeviceSyncOutcome.TransientFailure -> HostUpdateOutcome.UpdatedSyncFailed(newHost, res.message)
            DeviceSyncOutcome.Unpaired -> HostUpdateOutcome.Unpaired
            DeviceSyncOutcome.Skipped -> HostUpdateOutcome.UpdatedAndSynced(newHost)
        }
    }

    /** User-initiated Unpair Device: clears Device JWT (keeps hardwareFingerprint) and emits unpaired event. */
    suspend fun unpair() {
        store.clearPairing()
        _unpairedEvents.tryEmit(Unit)
    }

    internal data class ReconcileResult(
        val activeCount: Int,
        val activeRoomIds: List<Long>,
        val changedRoomIds: List<Long>,
        val defaultPlaylistId: Long?,
        val switchedActiveTo: Long?,
    )

    /**
     * Reconciles server `playlists[]` into Room keyed STRICTLY by stable `playlist.id` (`streamForgeId`),
     * never by `token` or `playlistUrl`, so token rotations preserve all channels, favorites, history,
     * custom groups, and last-channel state.
     */
    internal suspend fun reconcilePlaylists(
        serverUrl: String,
        incoming: List<StreamForgePlaylist>,
    ): ReconcileResult {
        val sorted = incoming.sortedBy { it.displayOrder }
        val activeRoomIds = ArrayList<Long>()
        val changedRoomIds = ArrayList<Long>()
        var defaultRoomId: Long? = null
        var primaryActiveRoomId: Long? = null

        val incomingIds = sorted.map { it.id }.toSet()

        db.withTransaction {
            val existingBySfId = db.playlists().streamForgeAll().associateBy { it.streamForgeId!! }

            for (p in sorted) {
                val resolvedUrl = p.resolvedPlaylistUrl(serverUrl)
                val resolvedEpg = p.resolvedEpgUrl(serverUrl)?.let(StreamForgeUrls::preferGzippedEpgUrl)
                val resolvedGuide = p.resolvedGuideUrl(serverUrl)
                val existing = existingBySfId[p.id]

                val roomId: Long
                if (existing == null) {
                    roomId = db.playlists().insert(
                        PlaylistEntity(
                            name = p.name,
                            type = PlaylistType.STREAMFORGE,
                            url = resolvedUrl,
                            epgUrl = resolvedEpg,
                            detectedEpgUrl = resolvedEpg,
                            enabled = p.isPlayable,
                            sortIndex = p.displayOrder,
                            streamForgeId = p.id,
                            streamForgeToken = p.token,
                            streamForgeOutputMode = p.outputMode,
                            streamForgeBackupVisibility = p.backupVisibility,
                            streamForgePinProtected = p.pinProtected,
                            streamForgePrimary = p.isPrimary,
                            streamForgeGuideUrl = resolvedGuide,
                        ),
                    )
                    if (p.isPlayable) changedRoomIds += roomId
                } else {
                    roomId = existing.id
                    val tokenRotated = existing.streamForgeToken != p.token && p.token.isNotBlank()
                    val becameActive = !existing.enabled && p.isPlayable
                    val updated = existing.copy(
                        name = p.name,
                        url = resolvedUrl ?: existing.url,
                        epgUrl = resolvedEpg ?: existing.epgUrl,
                        detectedEpgUrl = resolvedEpg ?: existing.detectedEpgUrl,
                        enabled = p.isPlayable,
                        sortIndex = p.displayOrder,
                        streamForgeToken = p.token,
                        streamForgeOutputMode = p.outputMode,
                        streamForgeBackupVisibility = p.backupVisibility,
                        streamForgePinProtected = p.pinProtected,
                        streamForgePrimary = p.isPrimary,
                        streamForgeGuideUrl = resolvedGuide,
                        // Clear ETag only when token rotated so next conditional GET fetches fresh token URLs.
                        playlistEtag = if (tokenRotated) null else existing.playlistEtag,
                    )
                    db.playlists().update(updated)

                    if (tokenRotated) {
                        val oldToken = existing.streamForgeToken.orEmpty()
                        if (oldToken.isNotBlank()) {
                            rewriteChannelTokensInTx(roomId, oldToken, p.token)
                        }
                        db.epg().autoSource(roomId)?.let { src ->
                            db.epg().updateSource(src.copy(url = resolvedEpg ?: src.url, etag = null))
                        }
                    }

                    if (p.isPlayable && (tokenRotated || becameActive)) {
                        changedRoomIds += roomId
                    }
                }

                if (p.isPlayable) {
                    activeRoomIds += roomId
                    if (defaultRoomId == null) defaultRoomId = roomId
                    if (p.isPrimary && primaryActiveRoomId == null) primaryActiveRoomId = roomId
                }
            }

            // Playlists removed from server response become disabled locally (never orphan local data unexpectedly).
            for ((sfId, stale) in existingBySfId) {
                if (sfId !in incomingIds) {
                    db.playlists().update(stale.copy(enabled = false, streamForgeToken = ""))
                }
            }
        }

        val chosenDefault = primaryActiveRoomId ?: defaultRoomId
        val curSettings = settings.settings.first()
        val curActive = curSettings.activePlaylistId?.let { db.playlists().get(it) }
        var switchedTo: Long? = null
        if (curActive != null && curActive.streamForgeId != null && (!curActive.enabled || curActive.streamForgeToken.isNullOrBlank())) {
            if (chosenDefault != null && chosenDefault != curActive.id) {
                settings.update { it.copy(activePlaylistId = chosenDefault) }
                switchedTo = chosenDefault
                val nextName = db.playlists().get(chosenDefault)?.name
                if (!nextName.isNullOrBlank()) {
                    _notices.tryEmit("Switched to $nextName")
                }
            }
        } else if (curActive == null && chosenDefault != null) {
            settings.update { it.copy(activePlaylistId = chosenDefault) }
            switchedTo = chosenDefault
        }

        return ReconcileResult(
            activeCount = activeRoomIds.size,
            activeRoomIds = activeRoomIds,
            changedRoomIds = changedRoomIds,
            defaultPlaylistId = chosenDefault,
            switchedActiveTo = switchedTo,
        )
    }

    /** Immediately updates stored channel live & backup URLs when a playlist token rotates. */
    private suspend fun rewriteChannelTokensInTx(playlistId: Long, oldToken: String, newToken: String) {
        val channels = db.channels().allInPlaylist(playlistId)
        for (ch in channels) {
            val newStreamUrl = StreamForgeUrls.rewriteTokenInLiveUrl(ch.streamUrl, oldToken, newToken)
            val backups = ch.parsedBackups()
            val newBackupsJson = if (backups.isEmpty()) ch.backupsJson else {
                StreamForgeJson.encodeBackups(
                    backups.map { b -> b.copy(uri = StreamForgeUrls.rewriteTokenInLiveUrl(b.uri, oldToken, newToken)) },
                )
            }
            if (newStreamUrl != ch.streamUrl || newBackupsJson != ch.backupsJson) {
                db.channels().updateStreamUrlsBlocking(ch.id, newStreamUrl, newBackupsJson)
            }
        }
    }

    companion object {
        const val FOREGROUND_DEBOUNCE_MS = 60_000L
        private const val INITIAL_BACKOFF_MS = 10_000L
        private const val MAX_BACKOFF_MS = 15 * 60_000L
        private const val LOOP_TICK_MS = 60_000L
    }
}
