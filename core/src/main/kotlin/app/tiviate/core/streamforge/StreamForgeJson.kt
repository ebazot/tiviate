package app.tiviate.core.streamforge

import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import okio.Buffer
import okio.BufferedSource

/**
 * Streaming Moshi JsonReader/JsonWriter codecs for StreamForge REST, WebSocket, and cached metadata JSON.
 * Reflection-free and Android 7 safe (no java.time / java.util.Base64).
 */
object StreamForgeJson {

    fun encodePairingRequest(hardwareFingerprint: String, deviceName: String, deviceType: String): String = writeJson { w ->
        w.beginObject()
        w.name("hardwareFingerprint").value(hardwareFingerprint.take(128))
        w.name("deviceName").value(deviceName.take(128))
        w.name("deviceType").value(deviceType)
        w.endObject()
    }

    fun encodeFavoriteRequest(playlistToken: String, channelId: String, isFavorite: Boolean?): String = writeJson { w ->
        w.beginObject()
        w.name("playlistToken").value(playlistToken)
        w.name("channelId").value(channelId)
        if (isFavorite != null) w.name("isFavorite").value(isFavorite)
        w.endObject()
    }

    fun encodeVerifyPinRequest(token: String, pin: String): String = writeJson { w ->
        w.beginObject()
        w.name("token").value(token)
        w.name("pin").value(pin)
        w.endObject()
    }

    fun parsePairingChallenge(source: BufferedSource, nowMs: Long = System.currentTimeMillis()): PairingChallenge? {
        val r = reader(source)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return null
        var pin: String? = null
        var secret: String? = null
        var expiresIso: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "pairingPin" -> pin = scalar(r)
                "pairingSecret" -> secret = scalar(r)
                "expiresAt" -> expiresIso = scalar(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        if (pin.isNullOrBlank() || secret.isNullOrBlank()) return null
        val expiresMs = StreamForgeUrls.parseIsoUtcMs(expiresIso) ?: (nowMs + 5 * 60_000L)
        return PairingChallenge(pin, secret, expiresIso.orEmpty(), expiresMs)
    }

    /**
     * Parses either a WebSocket push (`type == "DEVICE_PAIRED"`) or `GET /api/v1/devices/pair/status`.
     * Returns null if still pending (`isPaired == false`) or unrecognized message type.
     */
    fun parsePairingConfirmation(source: BufferedSource): PairingConfirmation? {
        val r = reader(source)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return null
        var type: String? = null
        var isPaired: Boolean? = null
        var deviceId: String? = null
        var deviceJwt: String? = null
        var playlistId: String? = null
        var playlistToken: String? = null
        var playlistName: String? = null
        var playlistActive: Boolean? = null
        var outputMode: String? = null
        var backupVisibility: String? = null
        var pinProtected: Boolean? = null
        var playlistUrl: String? = null
        var epgUrl: String? = null
        var guideUrl: String? = null
        var status: String? = null
        var playlistsPresent = false
        var playlists: List<StreamForgePlaylist> = emptyList()

        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "type" -> type = scalar(r)
                "isPaired" -> isPaired = boolScalar(r)
                "deviceId" -> deviceId = scalar(r)
                "deviceJwt" -> deviceJwt = scalar(r)
                "playlistId" -> playlistId = scalar(r)
                "playlistToken" -> playlistToken = scalar(r)
                "playlistName" -> playlistName = scalar(r)
                "playlistActive" -> playlistActive = boolScalar(r)
                "outputMode" -> outputMode = scalar(r)
                "backupVisibility" -> backupVisibility = scalar(r)
                "pinProtected" -> pinProtected = boolScalar(r)
                "playlistUrl" -> playlistUrl = scalar(r)
                "epgUrl" -> epgUrl = scalar(r)
                "guideUrl" -> guideUrl = scalar(r)
                "status" -> status = scalar(r)
                "playlists" -> {
                    if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                        playlistsPresent = true
                        playlists = readPlaylistsArray(r)
                    } else {
                        r.skipValue()
                    }
                }
                else -> r.skipValue()
            }
        }
        r.endObject()

        if (isPaired == false) return null
        if (type != null && !type.equals("DEVICE_PAIRED", ignoreCase = true)) return null
        if (deviceId.isNullOrBlank() || deviceJwt.isNullOrBlank()) return null

        val normalized = normalizePlaylists(
            playlistsPresent = playlistsPresent,
            playlists = playlists,
            legacyId = playlistId,
            legacyName = playlistName,
            legacyToken = playlistToken,
            legacyActive = playlistActive,
            legacyOutputMode = outputMode,
            legacyBackupVisibility = backupVisibility,
            legacyPinProtected = pinProtected,
            legacyPlaylistUrl = playlistUrl,
            legacyEpgUrl = epgUrl,
            legacyGuideUrl = guideUrl,
        )
        return PairingConfirmation(
            deviceId = deviceId,
            deviceJwt = deviceJwt,
            playlistToken = playlistToken,
            playlistName = playlistName,
            status = status,
            playlists = normalized,
        )
    }

    /** Parses `GET /api/v1/devices/me`, normalizing `playlists` by `displayOrder` and synthesizing legacy fallback. */
    fun parseDeviceMe(source: BufferedSource): DeviceMeResponse? {
        val r = reader(source)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return null
        var deviceId: String? = null
        var deviceName: String? = null
        var deviceType: String? = null
        var isPaired = true
        var playlistId: String? = null
        var playlistToken: String? = null
        var playlistName: String? = null
        var playlistActive: Boolean? = null
        var outputMode: String? = null
        var backupVisibility: String? = null
        var pinProtected: Boolean? = null
        var playlistUrl: String? = null
        var epgUrl: String? = null
        var guideUrl: String? = null
        var updatedAt: String? = null
        var playlistsPresent = false
        var playlists: List<StreamForgePlaylist> = emptyList()

        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "deviceId" -> deviceId = scalar(r)
                "deviceName" -> deviceName = scalar(r)
                "deviceType" -> deviceType = scalar(r)
                "isPaired" -> isPaired = boolScalar(r) ?: true
                "playlistId" -> playlistId = scalar(r)
                "playlistToken" -> playlistToken = scalar(r)
                "playlistName" -> playlistName = scalar(r)
                "playlistActive" -> playlistActive = boolScalar(r)
                "outputMode" -> outputMode = scalar(r)
                "backupVisibility" -> backupVisibility = scalar(r)
                "pinProtected" -> pinProtected = boolScalar(r)
                "playlistUrl" -> playlistUrl = scalar(r)
                "epgUrl" -> epgUrl = scalar(r)
                "guideUrl" -> guideUrl = scalar(r)
                "updatedAt" -> updatedAt = scalar(r)
                "playlists" -> {
                    if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                        playlistsPresent = true
                        playlists = readPlaylistsArray(r)
                    } else {
                        r.skipValue()
                    }
                }
                else -> r.skipValue()
            }
        }
        r.endObject()

        val id = deviceId?.takeIf { it.isNotBlank() } ?: return null
        val normalized = normalizePlaylists(
            playlistsPresent = playlistsPresent,
            playlists = playlists,
            legacyId = playlistId,
            legacyName = playlistName,
            legacyToken = playlistToken,
            legacyActive = playlistActive,
            legacyOutputMode = outputMode,
            legacyBackupVisibility = backupVisibility,
            legacyPinProtected = pinProtected,
            legacyPlaylistUrl = playlistUrl,
            legacyEpgUrl = epgUrl,
            legacyGuideUrl = guideUrl,
        )
        return DeviceMeResponse(
            deviceId = id,
            deviceName = deviceName,
            deviceType = deviceType,
            isPaired = isPaired,
            playlists = normalized,
            updatedAt = updatedAt,
        )
    }

    fun parseVerifyPin(source: BufferedSource): PinVerifyResponse {
        val r = reader(source)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return PinVerifyResponse(valid = false, pinProtected = true, error = "Invalid response")
        var valid = false
        var pinProtected = true
        var error: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "valid" -> valid = boolScalar(r) ?: false
                "pinProtected" -> pinProtected = boolScalar(r) ?: true
                "error" -> error = scalar(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return PinVerifyResponse(valid, pinProtected, error)
    }

    fun parseFavoriteSuccess(source: BufferedSource): Pair<Boolean, Boolean?> {
        val r = reader(source)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return false to null
        var success = false
        var isFavorite: Boolean? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "success" -> success = boolScalar(r) ?: false
                "isFavorite" -> isFavorite = boolScalar(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return success to isFavorite
    }

    /** Parses `GET /api/v1/tv/epg-guide`. */
    fun parseEpgGuide(source: BufferedSource): EpgGuideResponse {
        val r = reader(source)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) {
            return EpgGuideResponse(emptyList(), emptyList(), 0, 0, false, null, null, false)
        }
        val items = ArrayList<EpgGuideItem>()
        val groups = ArrayList<String>()
        var total = 0
        var favoritesCount = 0
        var hasMore = false
        var outputMode: String? = null
        var backupVisibility: String? = null
        var pinProtected = false

        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "items" -> if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                    r.beginArray()
                    while (r.hasNext()) readGuideItem(r)?.let { items += it }
                    r.endArray()
                } else r.skipValue()
                "groups" -> if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                    r.beginArray()
                    while (r.hasNext()) scalar(r)?.takeIf { it.isNotBlank() }?.let { groups += it }
                    r.endArray()
                } else r.skipValue()
                "total" -> total = intScalar(r) ?: 0
                "favoritesCount" -> favoritesCount = intScalar(r) ?: 0
                "hasMore" -> hasMore = boolScalar(r) ?: false
                "outputMode" -> outputMode = scalar(r)
                "backupVisibility" -> backupVisibility = scalar(r)
                "pinProtected" -> pinProtected = boolScalar(r) ?: false
                else -> r.skipValue()
            }
        }
        r.endObject()
        return EpgGuideResponse(items, groups, total, favoritesCount, hasMore, outputMode, backupVisibility, pinProtected)
    }

    fun encodeStreamMeta(meta: StreamMeta?): String? {
        if (meta == null) return null
        return writeJson { w ->
            w.beginObject()
            meta.id?.let { w.name("id").value(it) }
            meta.provider?.let { w.name("provider").value(it) }
            meta.name?.let { w.name("name").value(it) }
            meta.format?.let { w.name("format").value(it) }
            meta.status?.let { w.name("status").value(it) }
            meta.latencyMs?.let { w.name("latencyMs").value(it) }
            if (meta.isSaturated) w.name("isSaturated").value(true)
            w.endObject()
        }
    }

    fun decodeStreamMeta(json: String?): StreamMeta? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val r = reader(Buffer().writeUtf8(json))
            if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return null
            var id: String? = null
            var provider: String? = null
            var name: String? = null
            var format: String? = null
            var status: String? = null
            var latencyMs: Int? = null
            var isSaturated = false
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "id" -> id = scalar(r)
                    "provider" -> provider = scalar(r)
                    "name" -> name = scalar(r)
                    "format" -> format = scalar(r)
                    "status" -> status = scalar(r)
                    "latencyMs" -> latencyMs = intScalar(r)
                    "isSaturated" -> isSaturated = boolScalar(r) ?: false
                    else -> r.skipValue()
                }
            }
            r.endObject()
            StreamMeta(id, provider, name, format, status, latencyMs, isSaturated)
        }.getOrNull()
    }

    fun encodeBackups(backups: List<BackupStream>): String? {
        if (backups.isEmpty()) return null
        return writeJson { w ->
            w.beginArray()
            for (b in backups) {
                w.beginObject()
                w.name("priority").value(b.priority)
                w.name("id").value(b.id)
                b.provider?.let { w.name("provider").value(it) }
                b.name?.let { w.name("name").value(it) }
                b.format?.let { w.name("format").value(it) }
                b.status?.let { w.name("status").value(it) }
                b.latencyMs?.let { w.name("latencyMs").value(it) }
                w.name("uri").value(b.uri)
                if (b.isSaturated) w.name("isSaturated").value(true)
                w.endObject()
            }
            w.endArray()
        }
    }

    fun decodeBackups(json: String?): List<BackupStream> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val r = reader(Buffer().writeUtf8(json))
            if (r.peek() != JsonReader.Token.BEGIN_ARRAY) return emptyList()
            val out = ArrayList<BackupStream>()
            r.beginArray()
            while (r.hasNext()) {
                readBackupObject(r)?.let { out += it }
            }
            r.endArray()
            out.sortedBy { it.priority }
        }.getOrDefault(emptyList())
    }

    private fun readPlaylistsArray(r: JsonReader): List<StreamForgePlaylist> {
        val out = ArrayList<StreamForgePlaylist>()
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); continue }
            var id: String? = null
            var name: String? = null
            var token = ""
            var isActive = true
            var isPrimary = false
            var displayOrder = out.size
            var outputMode = StreamForgePlaylist.OUTPUT_PROXY
            var backupVisibility = StreamForgePlaylist.VISIBILITY_FULL
            var pinProtected = false
            var playlistUrl: String? = null
            var epgUrl: String? = null
            var guideUrl: String? = null

            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "id" -> id = scalar(r)
                    "name" -> name = scalar(r)
                    "token" -> token = scalar(r).orEmpty()
                    "isActive" -> isActive = boolScalar(r) ?: true
                    "isPrimary" -> isPrimary = boolScalar(r) ?: false
                    "displayOrder" -> displayOrder = intScalar(r) ?: out.size
                    "outputMode" -> outputMode = scalar(r) ?: StreamForgePlaylist.OUTPUT_PROXY
                    "backupVisibility" -> backupVisibility = scalar(r) ?: StreamForgePlaylist.VISIBILITY_FULL
                    "pinProtected" -> pinProtected = boolScalar(r) ?: false
                    "playlistUrl" -> playlistUrl = scalar(r)?.ifBlank { null }
                    "epgUrl" -> epgUrl = scalar(r)?.ifBlank { null }
                    "guideUrl" -> guideUrl = scalar(r)?.ifBlank { null }
                    else -> r.skipValue()
                }
            }
            r.endObject()
            val resolvedId = id?.takeIf { it.isNotBlank() } ?: continue
            out += StreamForgePlaylist(
                id = resolvedId,
                name = name?.takeIf { it.isNotBlank() } ?: "StreamForge",
                token = token,
                isActive = isActive,
                isPrimary = isPrimary,
                displayOrder = displayOrder,
                outputMode = outputMode,
                backupVisibility = backupVisibility,
                pinProtected = pinProtected,
                playlistUrl = playlistUrl,
                epgUrl = epgUrl,
                guideUrl = guideUrl,
            )
        }
        r.endArray()
        return out
    }

    private fun normalizePlaylists(
        playlistsPresent: Boolean,
        playlists: List<StreamForgePlaylist>,
        legacyId: String?,
        legacyName: String?,
        legacyToken: String?,
        legacyActive: Boolean?,
        legacyOutputMode: String?,
        legacyBackupVisibility: String?,
        legacyPinProtected: Boolean?,
        legacyPlaylistUrl: String?,
        legacyEpgUrl: String?,
        legacyGuideUrl: String?,
    ): List<StreamForgePlaylist> {
        if (playlistsPresent) {
            return playlists.sortedBy { it.displayOrder }
        }
        // Legacy server without `playlists[]`: synthesize a 1-element list if top-level fields are present.
        val hasLegacy = !legacyId.isNullOrBlank() || !legacyToken.isNullOrBlank() || !legacyPlaylistUrl.isNullOrBlank()
        if (!hasLegacy) return emptyList()
        return listOf(
            StreamForgePlaylist(
                id = legacyId?.takeIf { it.isNotBlank() } ?: "default",
                name = legacyName?.takeIf { it.isNotBlank() } ?: "StreamForge",
                token = legacyToken.orEmpty(),
                isActive = legacyActive ?: !legacyToken.isNullOrBlank(),
                isPrimary = true,
                displayOrder = 0,
                outputMode = legacyOutputMode ?: StreamForgePlaylist.OUTPUT_PROXY,
                backupVisibility = legacyBackupVisibility ?: StreamForgePlaylist.VISIBILITY_FULL,
                pinProtected = legacyPinProtected ?: false,
                playlistUrl = legacyPlaylistUrl?.ifBlank { null },
                epgUrl = legacyEpgUrl?.ifBlank { null },
                guideUrl = legacyGuideUrl?.ifBlank { null },
            ),
        )
    }

    private fun readGuideItem(r: JsonReader): EpgGuideItem? {
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); return null }
        var id: String? = null
        var name: String? = null
        var sourceStreamName: String? = null
        var providerName: String? = null
        var logo: String? = null
        var group: String? = null
        var streamUrl: String? = null
        var streamFormat: String? = null
        var isAvailable = true
        var latencyMs: Int? = null
        var isHttpUpstream = false
        var epgId: String? = null
        var isFavorite = false
        val backups = ArrayList<BackupStream>()
        val programmes = ArrayList<EpgGuideProgramme>()

        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "id" -> id = scalar(r)
                "name" -> name = scalar(r)
                "sourceStreamName" -> sourceStreamName = scalar(r)
                "providerName" -> providerName = scalar(r)
                "logo" -> logo = scalar(r)?.ifBlank { null }
                "group" -> group = scalar(r)?.ifBlank { null }
                "streamUrl" -> streamUrl = scalar(r)?.ifBlank { null }
                "streamFormat" -> streamFormat = scalar(r)?.ifBlank { null }
                "isAvailable" -> isAvailable = boolScalar(r) ?: true
                "latencyMs" -> latencyMs = intScalar(r)
                "isHttpUpstream" -> isHttpUpstream = boolScalar(r) ?: false
                "epgId" -> epgId = scalar(r)?.ifBlank { null }
                "isFavorite" -> isFavorite = boolScalar(r) ?: false
                "backups" -> if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                    r.beginArray()
                    while (r.hasNext()) readBackupObject(r)?.let { backups += it }
                    r.endArray()
                } else r.skipValue()
                "programmes" -> if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                    r.beginArray()
                    while (r.hasNext()) readGuideProgramme(r)?.let { programmes += it }
                    r.endArray()
                } else r.skipValue()
                else -> r.skipValue()
            }
        }
        r.endObject()
        val resolvedId = id?.takeIf { it.isNotBlank() } ?: return null
        return EpgGuideItem(
            id = resolvedId,
            name = name?.takeIf { it.isNotBlank() } ?: resolvedId,
            sourceStreamName = sourceStreamName,
            providerName = providerName,
            logo = logo,
            group = group,
            streamUrl = streamUrl,
            streamFormat = streamFormat,
            isAvailable = isAvailable,
            latencyMs = latencyMs,
            isHttpUpstream = isHttpUpstream,
            epgId = epgId,
            isFavorite = isFavorite,
            backups = backups.sortedBy { it.priority },
            programmes = programmes,
        )
    }

    private fun readGuideProgramme(r: JsonReader): EpgGuideProgramme? {
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); return null }
        var title: String? = null
        var description: String? = null
        var startMs: Long? = null
        var stopMs: Long? = null
        var category: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "title" -> title = scalar(r)
                "description", "desc" -> description = scalar(r)?.ifBlank { null }
                "start", "startTime", "startMs" -> startMs = parseTimeScalar(r)
                "end", "stop", "endTime", "stopMs" -> stopMs = parseTimeScalar(r)
                "category" -> category = scalar(r)?.ifBlank { null }
                else -> r.skipValue()
            }
        }
        r.endObject()
        val s = startMs ?: return null
        val e = stopMs ?: return null
        return EpgGuideProgramme(title.orEmpty(), description, s, e, category)
    }

    private fun readBackupObject(r: JsonReader): BackupStream? {
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); return null }
        var priority = 1
        var id: String? = null
        var provider: String? = null
        var name: String? = null
        var format: String? = null
        var status: String? = null
        var latencyMs: Int? = null
        var uri: String? = null
        var isSaturated = false
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "priority" -> priority = intScalar(r) ?: 1
                "id", "channelId", "stream_id" -> id = scalar(r)
                "provider", "providerName" -> provider = scalar(r)?.ifBlank { null }
                "name", "streamName", "sourceStreamName" -> name = scalar(r)?.ifBlank { null }
                "format", "streamFormat" -> format = scalar(r)?.ifBlank { null }
                "status", "streamStatus" -> status = scalar(r)?.ifBlank { null }
                "latencyMs", "latency_ms" -> latencyMs = intScalar(r)
                "uri", "url", "streamUrl" -> uri = scalar(r)?.ifBlank { null }
                "isSaturated", "is_saturated" -> isSaturated = boolScalar(r) ?: false
                else -> r.skipValue()
            }
        }
        r.endObject()
        val resolvedUri = uri?.takeIf { it.isNotBlank() } ?: return null
        val resolvedId = id?.takeIf { it.isNotBlank() } ?: "backup_$priority"
        return BackupStream(priority, resolvedId, provider, name, format, status, latencyMs, resolvedUri, isSaturated)
    }

    private fun parseTimeScalar(r: JsonReader): Long? {
        val raw = scalar(r) ?: return null
        raw.toLongOrNull()?.let { n ->
            return if (n < 100_000_000_000L) n * 1000L else n
        }
        return StreamForgeUrls.parseIsoUtcMs(raw)
    }

    private fun reader(source: BufferedSource): JsonReader = JsonReader.of(source).apply { isLenient = true }

    private fun scalar(r: JsonReader): String? = when (r.peek()) {
        JsonReader.Token.STRING, JsonReader.Token.NUMBER -> r.nextString()
        JsonReader.Token.BOOLEAN -> r.nextBoolean().toString()
        JsonReader.Token.NULL -> { r.nextNull<Unit>(); null }
        else -> { r.skipValue(); null }
    }

    private fun intScalar(r: JsonReader): Int? = scalar(r)?.trim()?.let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() }

    private fun boolScalar(r: JsonReader): Boolean? = when (r.peek()) {
        JsonReader.Token.BOOLEAN -> r.nextBoolean()
        JsonReader.Token.STRING, JsonReader.Token.NUMBER -> scalar(r)?.trim()?.let {
            it.equals("true", ignoreCase = true) || it == "1"
        }
        JsonReader.Token.NULL -> { r.nextNull<Unit>(); null }
        else -> { r.skipValue(); null }
    }

    private fun writeJson(block: (JsonWriter) -> Unit): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { block(it) }
        return buffer.readUtf8()
    }
}
