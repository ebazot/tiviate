package app.tiviate.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.tiviate.data.AppSettings
import app.tiviate.data.ChannelRepository
import app.tiviate.data.PlaylistChannel
import app.tiviate.data.SettingsStore
import app.tiviate.core.catchup.Catchup
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.sync.HttpClients
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** Starts the engine key of a film, an episode or a recording: what the engine plays as a file, not as live TV. */
internal const val VOD_KEY = "vod:"

/**
 * App-wide owner of the single player. The guide preview and fullscreen use the same engine, so
 * opening a channel from the preview never reconnects — important for providers that allow only
 * one connection.
 */
class PlayerController(
    private val context: Context,
    private val http: OkHttpClient,
    private val settingsStore: SettingsStore,
    private val channels: ChannelRepository,
    private val scope: CoroutineScope,
    private val streamForgeSync: app.tiviate.data.streamforge.StreamForgeSyncManager? = null,
    private val streamForgeClient: app.tiviate.data.streamforge.StreamForgeClient? = null,
) {
    private var engineOrNull: Media3Engine? = null
    private var settings = AppSettings()

    private val _previous = MutableStateFlow<ChannelEntity?>(null)
    /** The channel watched before the current one ("Previous channel"). */
    val previous: StateFlow<ChannelEntity?> = _previous

    /** True while the fullscreen player is on screen (picture-in-picture on Home only applies there). */
    /** The video is in view (fullscreen, or on top of the phone's Live screen): Home may switch to picture-in-picture. */
    @Volatile var fullscreenVisible: Boolean = false

    /** Picture-in-picture is showing; the player screen hides its panels then. */
    val inPip = MutableStateFlow(false)

    val pipOnHome: Boolean get() = settings.pipOnHome

    val backgroundPlayback: Boolean get() = settings.backgroundPlayback

    private val _current = MutableStateFlow<ChannelEntity?>(null)
    val current: StateFlow<ChannelEntity?> = _current

    private val _playingFrom = MutableStateFlow<PlaylistChannel?>(null)
    /** The stream on screen comes from this other playlist ([current] couldn't play); null = the channel's own link. */
    val playingFrom: StateFlow<PlaylistChannel?> = _playingFrom

    /** StreamForge runtime active stream (from X-Stream-* headers, #EXT-X-ACTIVE-STREAM, or selected variant). */
    private val _activeStream = MutableStateFlow<app.tiviate.core.streamforge.ActiveStreamInfo?>(null)
    val activeStream: StateFlow<app.tiviate.core.streamforge.ActiveStreamInfo?> = _activeStream

    /** Active playlist's StreamForge backup visibility ("FULL" | "STREAM_ONLY" | "HIDDEN"). */
    private val _backupVisibility = MutableStateFlow<String?>(null)
    val backupVisibility: StateFlow<String?> = _backupVisibility

    /** StreamForge bounded failover state machine for the current channel tune. */
    private val sfFailover = app.tiviate.core.streamforge.StreamFailoverState()
    private val sfPlaylistMeta = java.util.concurrent.ConcurrentHashMap<Long, PlaylistEntity>()
    private var sfAuthRecoveryTried = false

    /** This tune's failover: links tried (with their other format), what failed, the own link's issue, copies played. */
    private val tried = HashSet<String>()
    private val attempts = ArrayList<String>()
    private var ownIssue: PlaybackIssue? = null
    private var copies = 0
    /** Channels whose own link failed, and the copy that took over: later tunes go straight to it (until Home or "Try again"). */
    private val movedTo = HashMap<Long, PlaylistChannel>()
    /** Each playlist's server and backup addresses (Xtream), read when one of its channels is tuned: a failing link needs them at once. */
    private val servers = java.util.concurrent.ConcurrentHashMap<Long, Pair<String, String>>()

    private var historyJob: Job? = null

    /** A programme playing from the channel's archive (catch-up). */
    data class CatchupPlay(val title: String?, val startMs: Long, val stopMs: Long)
    private val _catchup = MutableStateFlow<CatchupPlay?>(null)
    /** The archived programme playing, or null while watching live. */
    val catchup: StateFlow<CatchupPlay?> = _catchup
    private var catchupUserAgent: String? = null

    /** A film or episode is playing (Movies & Series); live channels are off meanwhile. */
    @Volatile private var vodActive = false
    /** Session-only subtitle sync override while playing VOD; null = use the global setting. */
    private var vodSubtitleOffsetMs: Int? = null
    /** Active VOD title reference (playlistId, titleKey) for persisting subtitle sync from tools. */
    @Volatile private var vodTitleRef: Pair<Long, String>? = null
    /** The film or episode reached its end. */
    val vodEnded = MutableStateFlow(false)

    val isVodActive: Boolean get() = vodActive
    val currentVodSubtitleOffsetMs: Int? get() = vodSubtitleOffsetMs
    val currentVodTitleRef: Pair<Long, String>? get() = vodTitleRef

    /** Sets a session-only subtitle sync for the VOD title playing (null = fall back to global setting). */
    fun setVodSubtitleOffset(offsetMs: Int?) {
        vodSubtitleOffsetMs = offsetMs
        syncSubtitleOffset()
    }

    /** While Subtitle sync is open: the value being tried, over the saved one until the dialog has saved it. */
    private var subtitleOffsetTrial: Int? = null

    fun trySubtitleOffset(offsetMs: Int?) {
        subtitleOffsetTrial = offsetMs
        syncSubtitleOffset()
    }

    private fun syncSubtitleOffset() {
        val offsetMs = subtitleOffsetTrial ?: if (vodActive) {
            vodSubtitleOffsetMs ?: settings.subtitleOffsetMs
        } else {
            val key = _current.value?.let { "${it.playlistId}:${it.stableKey}" }
            settings.subtitleOffsetFor(key)
        }
        val limit = app.tiviate.ui.player.SUBTITLE_SYNC_LIMIT_MS
        engineOrNull?.setSubtitleOffsetMs(offsetMs.coerceIn(-limit, limit))
    }

    /** Plays a film or episode from [startAtMs]; the live channel stops (it comes back on the live screens). */
    fun playVod(
        url: String,
        key: String,
        startAtMs: Long,
        userAgent: String?,
        subtitle: ExternalSubtitle? = null,
        subtitleOffsetMs: Int? = null,
        titleRef: Pair<Long, String>? = null,
    ) {
        if (!foreground) return
        rowJob?.cancel()
        historyJob?.cancel()
        _current.value = null
        _catchup.value = null
        engineOrNull?.archiveSpan = null
        _playingFrom.value = null
        _activeStream.value = null
        vodActive = true
        vodTitleRef = titleRef
        vodSubtitleOffsetMs = subtitleOffsetMs
        syncSubtitleOffset()
        vodEnded.value = false
        engine.play(url, emptyMap(), userAgent ?: settings.defaultUserAgent ?: HttpClients.defaultUserAgent, "$VOD_KEY$key", startAtMs, subtitle = subtitle)
    }

    /** Leaves a film or episode: the player stops, so the live screens start the channel again. */
    fun stopVod() {
        if (!vodActive) return
        vodActive = false
        vodTitleRef = null
        vodSubtitleOffsetMs = null
        syncSubtitleOffset()
        engineOrNull?.stop()
    }

    /** The parental PIN was entered: locked channels play until the app leaves the screen (or "Stay unlocked" runs out). */
    val unlocked = MutableStateFlow(false)
    /** When a timed unlock ("Stay unlocked") ends; 0 = none. */
    var unlockedUntil = 0L
        private set

    fun unlock() {
        unlockedUntil = if (settings.unlockMinutes > 0) System.currentTimeMillis() + settings.unlockMinutes * 60_000L else 0L
        unlocked.value = true
    }
    /** A locked channel is waiting for the PIN; runs once the PIN is right. */
    val pinRequest = MutableStateFlow<(() -> Unit)?>(null)
    /** [pinRequest] is for switching to a locked playlist (the PIN pad says so), not a channel. */
    var pinForPlaylist = false
        private set

    /** True when [channel] needs the PIN first (the request is then shown and replayed after it). */
    private fun needsPin(channel: ChannelEntity, retry: () -> Unit): Boolean {
        val sfPlaylist = sfPlaylistMeta[channel.playlistId]
        if (sfPlaylist != null && streamForgeSync?.requestPinGateIfNeeded(sfPlaylist, retry) == true) return true
        if (unlocked.value || !app.tiviate.data.Parental.locked(settings, channel)) return false
        pinForPlaylist = false
        pinRequest.value = retry
        return true
    }

    /** True when switching to [playlistId] needs the PIN first (Lock with the PIN or StreamForge pinProtected); [retry] runs once it is right. */
    fun needsPlaylistPin(playlistId: Long, retry: () -> Unit): Boolean {
        val sfPlaylist = sfPlaylistMeta[playlistId]
        if (sfPlaylist != null && streamForgeSync?.requestPinGateIfNeeded(sfPlaylist, retry) == true) return true
        if (unlocked.value || !app.tiviate.data.Parental.playlistLocked(settings, playlistId)) return false
        pinForPlaylist = true
        pinRequest.value = retry
        return true
    }

    /** Caches a playlist's StreamForge metadata (outputMode, backupVisibility, pinProtected) for synchronous player checks. */
    fun cachePlaylistMeta(playlist: PlaylistEntity) {
        sfPlaylistMeta[playlist.id] = playlist
    }

    /** Sleep timer: app-wide, so it keeps counting in the guide too. */
    val sleep = SleepTimer()
    private val _sleepMinutes = MutableStateFlow<Int?>(null)
    /** Minutes left (null = off), refreshed while the timer runs. */
    val sleepMinutes: StateFlow<Int?> = _sleepMinutes
    private val _sleepDue = MutableStateFlow(false)
    /** True once the timer fired: playback is stopped and the app should close. */
    val sleepDue: StateFlow<Boolean> = _sleepDue
    private var sleepJob: Job? = null
    private var rowJob: Job? = null

    /** What plays now, without creating the player (background work: a worker mustn't start ExoPlayer for a look). */
    val playingKey: String? get() = engineOrNull?.state?.value?.channelKey

    /**
     * Created on first use so app start doesn't pay for codec/player setup. ExoPlayer must be
     * created on the main thread, so creation is always marshalled there.
     */
    val engine: Media3Engine
        get() {
            engineOrNull?.let { return it }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return Media3Engine(context, http, settings).also {
                    engineOrNull = it
                    it.onEnded = ::archiveEnded
                    it.onGiveUp = ::failover
                    it.onArchiveIgnored = ::archiveIgnored
                    it.onNotice = { text -> notices.tryEmit(text) }
                    it.onActiveStream = { info -> _activeStream.value = info }
                    syncSubtitleOffset()
                }
            }
            val created = java.util.concurrent.CompletableFuture<Media3Engine>()
            Handler(Looper.getMainLooper()).post { created.complete(engine) }
            return created.get()
        }

    init {
        scope.launch {
            settingsStore.settings.collect { s ->
                settings = s
                engineOrNull?.reconfigure(s)
                syncSubtitleOffset()
            }
        }
    }

    /**
     * False while the app is off screen (Home, TV standby). A zap, number entry or list autoplay that was
     * still pending then must not start a stream behind the TV's home screen (and hold the connection).
     */
    @Volatile var foreground = true

    /** Tunes [channel]. Re-tuning the channel that is already playing is a no-op (no reconnect). */
    fun tune(channel: ChannelEntity, playlistUserAgent: String?) {
        if (!foreground) return
        lastUserAgent = playlistUserAgent
        if (needsPin(channel) { tune(channel, playlistUserAgent) }) return
        val already = _current.value?.stableKey == channel.stableKey && _current.value?.playlistId == channel.playlistId
        if (already && engine.state.value.error == null && (engine.state.value.channelKey == channel.stableKey || _playingFrom.value != null)) return
        _current.value?.takeIf { it.stableKey != channel.stableKey }?.let { _previous.value = it }
        _current.value = channel
        _catchup.value = null
        engineOrNull?.archiveSpan = null
        vodActive = false
        vodTitleRef = null
        vodSubtitleOffsetMs = null
        syncSubtitleOffset()
        resetChain()
        val cachedPlaylist = sfPlaylistMeta[channel.playlistId]
        if (!servers.containsKey(channel.playlistId) || cachedPlaylist == null) scope.launch {
            channels.playlist(channel.playlistId)?.let { p ->
                servers[p.id] = p.xtreamServer.orEmpty() to p.xtreamBackupServers.orEmpty()
                sfPlaylistMeta[p.id] = p
                if (_current.value?.playlistId == p.id) {
                    _backupVisibility.value = p.streamForgeBackupVisibility
                }
            }
        }
        _backupVisibility.value = cachedPlaylist?.streamForgeBackupVisibility
        val copy = movedTo[channel.id]?.takeIf { settings.failoverToOtherPlaylists && allowed(it.channel) }
        if (copy != null) playCopy(copy) else playOwn(channel, playlistUserAgent)
        scope.launch { settingsStore.update { it.copy(lastChannelKey = channel.stableKey, lastChannelPlaylistId = channel.playlistId) } }
        trackHistory(channel)
        followRow(channel)
    }

    private fun playOwn(channel: ChannelEntity, playlistUserAgent: String?) {
        _playingFrom.value = null
        val playlist = sfPlaylistMeta[channel.playlistId]
        val outputMode = playlist?.streamForgeOutputMode ?: app.tiviate.core.streamforge.StreamForgePlaylist.OUTPUT_PROXY
        val primaryMeta = channel.parsedStreamMeta()
        val backups = channel.parsedBackups()
        val candidate = sfFailover.reset(channel.stableKey, channel.streamUrl, primaryMeta, backups, outputMode)
        val initialActive = if (primaryMeta != null || backups.isNotEmpty() || playlist?.streamForgeId != null) {
            app.tiviate.core.streamforge.ActiveStreamInfo(
                channelId = channel.streamForgeChannelId ?: primaryMeta?.id,
                activeId = primaryMeta?.id ?: channel.streamForgeChannelId,
                role = app.tiviate.core.streamforge.ActiveStreamInfo.ROLE_PRIMARY,
                priority = 0,
                provider = primaryMeta?.provider,
                name = primaryMeta?.name ?: channel.name,
                format = candidate.format,
                failover = "none",
            )
        } else null
        _activeStream.value = initialActive
        markTried(channel.streamUrl)
        // Initial automatic playback plays primary URL WITHOUT strict=1 so server pre-route/runtime failover works.
        engine.play(
            channel.streamUrl, headers(channel), userAgent(channel, playlistUserAgent), channel.stableKey,
            drm = DrmSupport.of(channel), manifestMime = formatMime(candidate.format) ?: DrmSupport.mime(channel.manifestType),
        )
        engine.setActiveStreamInfo(initialActive)
    }

    /**
     * Manual StreamForge stream / backup variant switch from the in-player Stream Switcher.
     * Uses `&strict=1`, closes the previous stream first (`max_connections = 1`), and applies format-aware
     * MIME type (`HLS` vs `MPEGTS`). Also supports archive catch-up backup switching via `?utc=&lutc=&backup=&strict=1`.
     */
    fun selectStreamForgeVariant(variantKey: String) {
        val own = _current.value ?: return
        if (vodActive) return
        val candidate = sfFailover.selectManual(variantKey) ?: return
        val activeCatchup = _catchup.value
        val targetUrl = if (activeCatchup != null) {
            val backupParam = if (candidate.key == app.tiviate.core.streamforge.StreamFailoverState.KEY_PRIMARY) "primary" else candidate.key
            app.tiviate.core.streamforge.StreamForgeUrls.liveCatchupUrl(
                liveUrl = own.streamUrl,
                startMs = activeCatchup.startMs,
                nowMs = System.currentTimeMillis(),
                backupId = backupParam,
                strict = true,
            )
        } else {
            candidate.url
        }
        val info = app.tiviate.core.streamforge.ActiveStreamInfo(
            channelId = own.streamForgeChannelId,
            activeId = if (candidate.key == app.tiviate.core.streamforge.StreamFailoverState.KEY_PRIMARY) own.streamForgeChannelId else candidate.key,
            role = candidate.role,
            priority = candidate.priority,
            provider = candidate.provider,
            name = candidate.name,
            format = candidate.format,
            failover = "manual",
            failoverReason = "manual_selection",
        )
        _activeStream.value = info
        _playingFrom.value = null
        // Cleanly release previous stream connection before opening the new variant (max_connections = 1 safety).
        engine.stop()
        engine.play(
            targetUrl, headers(own), userAgent(own, lastUserAgent), own.stableKey,
            drm = DrmSupport.of(own), manifestMime = formatMime(candidate.format) ?: DrmSupport.mime(own.manifestType),
            quick = true,
        )
        engine.setActiveStreamInfo(info)
    }

    /**
     * Loads fresh StreamForge stream variants (Primary + Backups) for the in-player Stream Switcher.
     * In Xtream mode when `server_info.extensions.stream_backups.version >= 1`, fetches live health
     * via `action=get_stream_backups&stream_id={id}` and updates the failover state machine.
     */
    suspend fun loadStreamForgeVariants(channel: ChannelEntity): Pair<app.tiviate.core.streamforge.StreamMeta?, List<app.tiviate.core.streamforge.BackupStream>> {
        val playlist = sfPlaylistMeta[channel.playlistId] ?: channels.playlist(channel.playlistId)?.also { sfPlaylistMeta[it.id] = it }
        var primary = channel.parsedStreamMeta()
        var backups = channel.parsedBackups()
        if (playlist != null &&
            playlist.type == app.tiviate.data.db.PlaylistType.XTREAM &&
            playlist.xtreamStreamBackupsVersion >= 1 &&
            streamForgeClient != null &&
            !playlist.xtreamServer.isNullOrBlank() &&
            !playlist.xtreamUser.isNullOrBlank() &&
            !playlist.xtreamPass.isNullOrBlank()
        ) {
            val streamId = channel.streamForgeChannelId ?: channel.stableKey.removePrefix("x:").substringBefore('@').substringBefore('#')
            val creds = app.tiviate.core.xtream.XtreamCredentials(playlist.xtreamServer, playlist.xtreamUser, playlist.xtreamPass)
            val live = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                streamForgeClient.fetchXtreamBackups(creds, streamId, playlist.userAgent)
            }
            if (live != null) {
                if (live.primary != null) primary = live.primary
                if (live.backups.isNotEmpty()) backups = live.backups
                if (!live.backupVisibility.isNullOrBlank()) _backupVisibility.value = live.backupVisibility
                sfFailover.updateHealth(primary, backups)
            }
        }
        return primary to backups
    }

    private fun formatMime(format: String?): String? = when (format?.uppercase()) {
        "HLS" -> androidx.media3.common.MimeTypes.APPLICATION_M3U8
        "MPEGTS", "TS" -> androidx.media3.common.MimeTypes.VIDEO_MP2T
        else -> null
    }

    /** Its own engine key: stable keys repeat across playlists, and the viewer's row must never rewrite the copy's link. */
    private fun playCopy(copy: PlaylistChannel) {
        val own = _current.value ?: return
        val c = copy.channel
        movedTo[own.id] = copy
        _playingFrom.value = copy
        markTried(c.streamUrl)
        copies++
        engine.play(
            c.streamUrl, headers(c), userAgent(c, copy.playlist.userAgent), "${c.playlistId}:${c.stableKey}",
            drm = DrmSupport.of(c), manifestMime = DrmSupport.mime(c.manifestType), quick = true,
        )
    }

    /** [own] from one of its provider's backup addresses ([url]): still the channel's own stream, on another server. */
    private fun playBackup(own: ChannelEntity, url: String) {
        _playingFrom.value = null
        markTried(url)
        app.tiviate.data.EventLog.note("Player", "Trying the playlist's backup address ${runCatching { java.net.URI(url).host }.getOrNull()}")
        engine.play(url, headers(own), userAgent(own, lastUserAgent), own.stableKey, drm = DrmSupport.of(own), manifestMime = DrmSupport.mime(own.manifestType), quick = true)
    }

    /** Plays one of the channel's sources the viewer picked by hand: the picked link stays until the next tune. */
    fun playSource(source: PlaylistChannel) {
        val own = _current.value ?: return
        if (vodActive || _catchup.value != null) return
        resetChain()
        if (source.channel.id == own.id) playOwn(own, lastUserAgent) else playCopy(source)
    }

    private fun markTried(url: String) {
        tried += url
        StreamFallback.otherFormat(url)?.let { tried += it }
    }

    private fun resetChain() {
        tried.clear()
        attempts.clear()
        ownIssue = null
        copies = 0
        sfAuthRecoveryTried = false
    }

    internal fun allowed(c: ChannelEntity) = unlocked.value || !app.tiviate.data.Parental.locked(settings, c)

    /**
     * The engine gave up on the live channel:
     * 1. StreamForge 401/403 token-rotation self-healing (calls devices/me and retries once with rotated token)
     * 2. StreamForge bounded multi-stream failover (DIRECT->proxy=1 once, then untested backups with &strict=1 in health/priority order)
     * 3. Xtream backup server addresses / sibling copies / other playlists
     * 4. Error card with Retry when all candidates are exhausted (never loops infinitely).
     */
    private fun failover(issue: PlaybackIssue, detail: String?): Boolean {
        val own = _current.value ?: return false
        if (vodActive) return false

        // 1. StreamForge 401/403 token-rotation self-healing on live or timeshift streams.
        val isAuthFailure = detail?.contains("401") == true || detail?.contains("403") == true || issue == PlaybackIssue.ACCESS_DENIED
        val sfPlaylist = sfPlaylistMeta[own.playlistId]
        if (isAuthFailure && !sfAuthRecoveryTried && sfPlaylist?.streamForgeId != null && streamForgeSync != null) {
            sfAuthRecoveryTried = true
            val started = engine.startCount
            scope.launch {
                val recovered = runCatching { streamForgeSync.recoverFromAuthError(own.playlistId) }.getOrDefault(false)
                val e = engineOrNull ?: return@launch
                if (e.startCount != started || e.state.value.channelKey == null) return@launch
                if (recovered) {
                    val refreshed = channels.byKey(own.playlistId, own.stableKey) ?: own
                    val updatedPlaylist = channels.playlist(own.playlistId)
                    updatedPlaylist?.let { sfPlaylistMeta[it.id] = it }
                    val cPlay = _catchup.value
                    if (cPlay != null) {
                        playCatchup(refreshed, updatedPlaylist, cPlay.title, cPlay.startMs, cPlay.stopMs)
                    } else {
                        _current.value = refreshed
                        playOwn(refreshed, updatedPlaylist?.userAgent ?: lastUserAgent)
                    }
                    return@launch
                }
                e.showIssue(issue, detail)
            }
            return true
        }

        if (_catchup.value != null) return false

        // 2. StreamForge bounded primary -> proxy=1 (DIRECT) -> ordered backup failover (with strict=1).
        val from = _playingFrom.value
        if (from == null) {
            val allowProxy = issue == PlaybackIssue.NO_CONNECTION || issue == PlaybackIssue.ACCESS_DENIED || issue == PlaybackIssue.CHANNEL_UNAVAILABLE
            val sfNext = sfFailover.nextAfterFailure(allowProxyFallback = allowProxy)
            if (sfNext != null) {
                if (ownIssue == null) ownIssue = issue
                attempts += listOfNotNull(sfNext.provider, detail).joinToString(": ")
                val info = app.tiviate.core.streamforge.ActiveStreamInfo(
                    channelId = own.streamForgeChannelId,
                    activeId = if (sfNext.key == app.tiviate.core.streamforge.StreamFailoverState.KEY_PRIMARY) own.streamForgeChannelId else sfNext.key,
                    role = sfNext.role,
                    priority = sfNext.priority,
                    provider = sfNext.provider,
                    name = sfNext.name,
                    format = sfNext.format,
                    failover = if (sfNext.isProxyFallback) "runtime" else "runtime",
                    failoverReason = detail ?: issue.name.lowercase(),
                )
                _activeStream.value = info
                app.tiviate.data.EventLog.note(
                    "StreamForge",
                    if (sfNext.isProxyFallback) "${own.name}: DIRECT failed ($detail), retrying with proxy=1"
                    else "${own.name}: failing over to ${sfNext.role} #${sfNext.priority} (${sfNext.provider ?: sfNext.key})",
                )
                engine.play(
                    sfNext.url, headers(own), userAgent(own, lastUserAgent), own.stableKey,
                    drm = DrmSupport.of(own), manifestMime = formatMime(sfNext.format) ?: DrmSupport.mime(own.manifestType),
                    quick = true,
                )
                engine.setActiveStreamInfo(info)
                return true
            }
        }

        // 3. Existing provider backup servers & cross-playlist failover.
        val backup = if (from != null) null else servers[own.playlistId]?.let { (server, backups) ->
            app.tiviate.core.xtream.XtreamServers.onBackups(own.streamUrl, server.ifEmpty { null }, app.tiviate.core.xtream.XtreamServers.parse(backups))
        }?.firstOrNull { it !in tried }
        if (backup == null && !settings.failoverToOtherPlaylists) return false
        if (from == null) ownIssue = issue
        attempts += listOfNotNull(from?.playlist?.name, detail).joinToString(": ")
        val started = engine.startCount
        val others = settings.failoverToOtherPlaylists
        scope.launch {
            val sibling = if (others && (settings.repeatsAsSources || settings.qualityCopiesAsOne) && settings.failoverWithinPlaylist) runCatching { channels.siblingSources(own) }.getOrDefault(emptyList())
                .firstOrNull { it.channel.streamUrl !in tried && allowed(it.channel) } else null
            val next = if (!others) null else runCatching { channels.elsewhere(own) }.getOrDefault(emptyList())
                .firstOrNull { it.channel.streamUrl !in tried && allowed(it.channel) }?.takeIf { copies < MAX_COPIES }
            val e = engineOrNull ?: return@launch
            if (e.startCount != started || e.state.value.channelKey == null) return@launch // a tune, retry or stop came first
            when {
                backup != null -> playBackup(own, backup)
                sibling != null -> playCopy(sibling)
                next != null -> playCopy(next)
                own.streamUrl !in tried -> { movedTo.remove(own.id); playOwn(own, lastUserAgent) } // came straight to a copy: the own link once more
                else -> {
                    movedTo.remove(own.id)
                    _playingFrom.value = null
                    e.showIssue(ownIssue ?: issue, attempts.filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null })
                }
            }
        }
        return true
    }

    /** "Try again" on the error card: starts over from the channel's own link; other playlists follow if it fails again. */
    fun retry() {
        val own = _current.value
        if (own == null || vodActive || _catchup.value != null) return engine.retryNow()
        resetChain()
        movedTo.remove(own.id)
        if (engine.state.value.channelKey == own.stableKey && !sfFailover.hasBackups()) {
            _playingFrom.value = null
            markTried(own.streamUrl)
            engine.retryNow()
        } else {
            playOwn(own, lastUserAgent)
        }
    }

    private fun headers(channel: ChannelEntity) = channel.requestHeaders()

    private fun userAgent(channel: ChannelEntity, playlistUserAgent: String?) =
        channel.userAgent ?: playlistUserAgent ?: app.tiviate.data.stalker.StalkerLinks.userAgent(channel.streamUrl) ?: settings.defaultUserAgent ?: HttpClients.defaultUserAgent

    /**
     * Plays a programme from the channel's archive: one that already aired, or the one on air from its start (discussion
     * #184). False when the channel has no archive for it (the caller then plays the channel live).
     */
    fun playCatchup(channel: ChannelEntity, playlist: PlaylistEntity?, title: String?, startMs: Long, stopMs: Long): Boolean {
        if (!foreground) return false
        playlist?.let { sfPlaylistMeta[it.id] = it }
        val now = System.currentTimeMillis()
        val isStreamForge = playlist?.type == app.tiviate.data.db.PlaylistType.STREAMFORGE ||
            app.tiviate.core.streamforge.StreamForgeUrls.isStreamForgeTokenLiveUrl(channel.streamUrl)
        val rawType = if (isStreamForge && (channel.catchupDays ?: 0) > 0 && channel.catchupSource.isNullOrBlank()) {
            Catchup.STREAMFORGE
        } else {
            channel.catchupType
        }
        val type = Catchup.effectiveType(rawType, channel.catchupSource, settings.catchupGuess)
        val onAir = Catchup.fromStart(type, channel.catchupSource, channel.catchupDays, startMs, stopMs, now)
        if (!onAir && !Catchup.available(type, channel.catchupSource, channel.catchupDays, startMs, stopMs, now)) return false
        if (needsPin(channel) { playCatchup(channel, playlist, title, startMs, stopMs) }) return true
        // java.util time zones: Android 7 boxes have no java.time (GitHub #55: archive playback closed Tiviate there).
        val serverZone = Catchup.zone(playlist?.serverTimezone)
        val urls = Catchup.urls(type, channel.catchupSource, channel.streamUrl, startMs, stopMs, now, serverZone ?: Catchup.UTC, local = serverZone ?: java.util.TimeZone.getDefault())
            .ifEmpty { return false }
        app.tiviate.data.EventLog.note(
            "Archive", "${channel.name}: type ${type ?: "none"}, ${(stopMs - startMs) / 60_000} min, ${(now - startMs) / 60_000} min ago${if (onAir) ", on air" else ""}; " +
                urls.joinToString { app.tiviate.data.Logs.archiveForm(it) },
        )
        _current.value?.takeIf { it.stableKey != channel.stableKey }?.let { _previous.value = it }
        _current.value = channel
        _catchup.value = CatchupPlay(title, startMs, stopMs)
        sfFailover.reset(
            channel.stableKey, channel.streamUrl, channel.parsedStreamMeta(), channel.parsedBackups(),
            playlist?.streamForgeOutputMode ?: app.tiviate.core.streamforge.StreamForgePlaylist.OUTPUT_PROXY,
        )
        _backupVisibility.value = playlist?.streamForgeBackupVisibility
        // The bar measures the programme the guide announced, not the window the provider served.
        engine.archiveSpan = startMs to stopMs
        engine.archiveToNow = onAir
        engine.archiveLive = channel.streamUrl
        engine.archiveFrom = { from ->
            val currentNow = System.currentTimeMillis()
            if (type == Catchup.STREAMFORGE) {
                val parts = app.tiviate.core.streamforge.StreamForgeUrls.parseLiveUrl(channel.streamUrl)
                val tsUtc = parts?.token?.let { tok ->
                    app.tiviate.core.streamforge.StreamForgeUrls.timeshiftUtcUrl(parts.baseUrl, tok, parts.channelId, from, currentNow)
                }
                val liveUtc = app.tiviate.core.streamforge.StreamForgeUrls.liveCatchupUrl(channel.streamUrl, from, currentNow)
                listOfNotNull(tsUtc, liveUtc) + Catchup.urls(type, channel.catchupSource, channel.streamUrl, from, stopMs, currentNow, Catchup.UTC, local = Catchup.UTC)
            } else {
                Catchup.urls(type, channel.catchupSource, channel.streamUrl, from, stopMs, currentNow, serverZone ?: Catchup.UTC, local = serverZone ?: java.util.TimeZone.getDefault())
            }
        }
        _playingFrom.value = null
        vodActive = false
        vodTitleRef = null
        vodSubtitleOffsetMs = null
        syncSubtitleOffset()
        catchupUserAgent = playlist?.userAgent
        engine.play(
            urls.first(), headers(channel), userAgent(channel, playlist?.userAgent), "${channel.stableKey}@$startMs",
            drm = DrmSupport.of(channel), alternatives = urls.drop(1),
        )
        followRow(channel)
        return true
    }

    /** #105 (Denio-7): saves the archived programme playing, with the link that plays it; false when no archive plays. */
    fun recordArchive(): Boolean {
        val play = _catchup.value ?: return false
        val channel = _current.value ?: return false
        val link = engine.archiveLinkFromStart() ?: return false
        scope.launch { app.tiviate.data.record.Recordings.recordArchive(context, channel, play.title ?: channel.name, play.startMs, play.stopMs, link) }
        return true
    }

    /** Short messages for the viewer (English, translated where shown). */
    val notices = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** The server sent live TV for every archive link (GitHub #31): the channel plays live, and the viewer is told why. */
    private fun archiveIgnored() {
        val channel = _current.value ?: return
        if (_catchup.value == null) return
        notices.tryEmit("No archive for this programme: the channel's server sent live TV")
        Handler(Looper.getMainLooper()).post { tune(channel, catchupUserAgent) }
    }

    /** An archived programme reached its end: carry on with the channel live. */
    private fun archiveEnded(): Boolean {
        if (vodActive) { vodEnded.value = true; return true }
        val channel = _current.value ?: return false
        if (_catchup.value == null) return false
        Handler(Looper.getMainLooper()).post { tune(channel, catchupUserAgent) }
        return true
    }

    /** Keeps [current] in step with the database: a resync or guide link updates the playing channel. */
    private fun followRow(channel: ChannelEntity) {
        rowJob?.cancel()
        rowJob = scope.launch {
            channels.observe(channel.playlistId, channel.stableKey).filterNotNull().collect { row ->
                if (_current.value?.stableKey != row.stableKey) return@collect
                _current.value = row
                engineOrNull?.updateUrl(row.stableKey, row.streamUrl)
            }
        }
    }

    /** Starts the sleep timer for [minutes], or turns it off when null. */
    fun setSleepTimer(minutes: Int?) {
        sleepJob?.cancel()
        if (minutes == null) {
            sleep.cancel()
            _sleepMinutes.value = null
            return
        }
        sleep.start(minutes)
        _sleepMinutes.value = sleep.minutesLeft()
        sleepJob = scope.launch {
            while (isActive) {
                delay(15_000)
                _sleepMinutes.value = sleep.minutesLeft()
                if (sleep.isDue()) {
                    sleep.cancel()
                    _sleepMinutes.value = null
                    stop()
                    _sleepDue.value = true
                    break
                }
            }
        }
    }

    fun consumeSleepDue() {
        _sleepDue.value = false
    }

    /** The app left the screen: playback stops, and so does the sleep timer (it would close the app next time). */
    /** [resumeLater]: false when the viewer stopped it (Stop in the background-playback notification). */
    fun onAppHidden(resumeLater: Boolean = true) {
        foreground = false
        if (System.currentTimeMillis() >= unlockedUntil) unlocked.value = false // locked channels ask again next time (unless "Stay unlocked" still runs)
        pinRequest.value = null
        setSleepTimer(null)
        consumeSleepDue()
        movedTo.clear() // the channel's own link gets its chance again next time
        // GitHub #86: the live channel playing (or still loading) comes back with the app, not "Tap a channel".
        hiddenWhile = _current.value?.takeIf { resumeLater && !vodActive && _catchup.value == null }?.let { it to lastUserAgent }
        stop()
    }

    /** The live channel the app was playing when it left the screen, with its playlist's User-Agent. */
    private var hiddenWhile: Pair<ChannelEntity, String?>? = null

    /** Back on screen: the channel [onAppHidden] stopped plays again; false when there was none. */
    fun resumeAfterHidden(): Boolean {
        val (channel, userAgent) = hiddenWhile ?: return false
        hiddenWhile = null
        if (_current.value == null) tune(channel, userAgent)
        return true
    }

    /** Nothing comes back with the app: another player took over the channel. */
    fun forgetHidden() { hiddenWhile = null }

    /** The live channel stopped by [pauseForScreen], with its playlist's User-Agent. */
    private var stoppedForScreen: Pair<ChannelEntity, String?>? = null
    private var lastUserAgent: String? = null

    /** A screen without the video opened (Settings, Movies & Series…): live TV stops instead of playing on behind it. */
    fun pauseForScreen() {
        val channel = _current.value ?: return
        if (vodActive || _catchup.value != null || engineOrNull?.state?.value?.channelKey == null) return
        stoppedForScreen = channel to lastUserAgent
        stop()
    }

    /** Back on a screen with the video: the channel [pauseForScreen] stopped plays again, live. */
    fun resumeAfterScreen() {
        val (channel, userAgent) = stoppedForScreen ?: return
        stoppedForScreen = null
        if (_current.value == null) tune(channel, userAgent)
    }

    fun stop() {
        historyJob?.cancel()
        rowJob?.cancel()
        engineOrNull?.stop()
        _current.value = null
        _catchup.value = null
        engineOrNull?.archiveSpan = null
        _playingFrom.value = null
        _activeStream.value = null
    }

    fun release() {
        stop()
        engineOrNull?.release()
        engineOrNull = null
    }

    /** Recent records a channel after the chosen delay (5 s by default), then adds watch time every minute. */
    private fun trackHistory(channel: ChannelEntity) {
        historyJob?.cancel()
        historyJob = scope.launch {
            val delaySec = settings.recentDelaySec.coerceIn(1, 120)
            delay(delaySec * 1_000L)
            channels.recordWatch(channel.playlistId, channel.stableKey, delaySec, keep = settings.recentCount)
            var noted: Long? = null // start of the programme last put in the programme history
            while (isActive) {
                delay(60_000)
                channels.recordWatch(channel.playlistId, channel.stableKey, 60, keep = settings.recentCount)
                // A minute or more of a programme: it goes into "Programmes you watched".
                val ref = channel.epgRef ?: continue
                val now = channels.nowNext(listOf(ref))[ref]?.now ?: continue
                if (!settings.programmeHistoryOn || now.startMs == noted) continue
                noted = now.startMs
                val watched = app.tiviate.data.WatchedProgramme(now.startMs, now.stopMs, channel.playlistId, channel.stableKey, channel.name, now.title)
                settingsStore.update { it.copy(programmeHistory = app.tiviate.data.rememberProgramme(it.programmeHistory, watched)) }
            }
        }
    }

    suspend fun currentSettings(): AppSettings = settingsStore.settings.first()

    companion object {
        /** Other playlists tried per tune, at most. */
        private const val MAX_COPIES = 3
    }
}
