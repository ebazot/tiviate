package app.tiviate.core.xtream

import app.tiviate.core.streamforge.BackupStream
import app.tiviate.core.streamforge.StreamForgeUrls
import app.tiviate.core.streamforge.StreamMeta
import app.tiviate.core.streamforge.XtreamBackupInfo
import app.tiviate.core.streamforge.XtreamEpgListing
import com.squareup.moshi.JsonReader
import okio.BufferedSource
import okio.ByteString.Companion.decodeBase64

/**
 * Streaming readers for Xtream Codes `player_api.php` responses. Panels disagree on whether
 * numbers are JSON numbers or strings, so every scalar is read leniently.
 */
object XtreamJson {

    fun account(src: BufferedSource): XtreamAccount {
        val r = xtreamReader(src)
        var account = XtreamAccount(null, null, null, null, authorized = false, allowedFormats = emptyList())
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return account
        r.beginObject()
        var timezone: String? = null
        var backupsVersion = 0
        while (r.hasNext()) {
            when (r.nextName()) {
                "user_info" -> if (r.peek() == JsonReader.Token.BEGIN_OBJECT) account = readUserInfo(r) else r.skipValue()
                "server_info" -> if (r.peek() == JsonReader.Token.BEGIN_OBJECT) {
                    val info = readServerInfo(r)
                    timezone = info.first
                    backupsVersion = info.second
                } else r.skipValue()
                else -> r.skipValue()
            }
        }
        r.endObject()
        return account.copy(timezone = timezone, streamBackupsVersion = backupsVersion)
    }

    private fun readServerInfo(r: JsonReader): Pair<String?, Int> {
        var zone: String? = null
        var backupsVersion = 0
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "timezone" -> zone = scalar(r)?.takeIf { it.isNotBlank() }
                "extensions" -> if (r.peek() == JsonReader.Token.BEGIN_OBJECT) {
                    r.beginObject()
                    while (r.hasNext()) {
                        if (r.nextName() == "stream_backups" && r.peek() == JsonReader.Token.BEGIN_OBJECT) {
                            r.beginObject()
                            while (r.hasNext()) {
                                if (r.nextName() == "version") backupsVersion = scalar(r)?.toLongValue()?.toInt() ?: 0
                                else r.skipValue()
                            }
                            r.endObject()
                        } else {
                            r.skipValue()
                        }
                    }
                    r.endObject()
                } else r.skipValue()
                else -> r.skipValue()
            }
        }
        r.endObject()
        return zone to backupsVersion
    }

    private fun readUserInfo(r: JsonReader): XtreamAccount {
        var auth = false
        var status: String? = null
        var exp: Long? = null
        var max: Int? = null
        var active: Int? = null
        var formats = emptyList<String>()
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "auth" -> auth = scalar(r).let { it == "1" || it.equals("true", ignoreCase = true) }
                "status" -> status = scalar(r)
                "exp_date" -> exp = scalar(r)?.toLongValue()?.takeIf { it > 0 }?.times(1_000L)
                "max_connections" -> max = scalar(r)?.toLongValue()?.toInt()
                "active_cons" -> active = scalar(r)?.toLongValue()?.toInt()
                "allowed_output_formats" -> formats = stringArray(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return XtreamAccount(status, exp, max, active, auth, formats)
    }

    fun categories(src: BufferedSource): List<XtreamCategory> {
        val r = xtreamReader(src)
        val out = ArrayList<XtreamCategory>()
        if (r.peek() != JsonReader.Token.BEGIN_ARRAY) return out
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); continue }
            var id: String? = null
            var name: String? = null
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "category_id" -> id = scalar(r)
                    "category_name" -> name = scalar(r)
                    else -> r.skipValue()
                }
            }
            r.endObject()
            if (!id.isNullOrBlank() && !name.isNullOrBlank()) out += XtreamCategory(id, name.trim())
        }
        r.endArray()
        return out
    }

    /** Emits each valid live stream; returns how many were emitted. Malformed items are skipped. */
    fun liveStreams(src: BufferedSource, onStream: (XtreamLiveStream) -> Unit): Int {
        val r = xtreamReader(src)
        if (r.peek() != JsonReader.Token.BEGIN_ARRAY) return 0
        var count = 0
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); continue }
            var id: Long? = null
            var num: Int? = null
            var name: String? = null
            var icon: String? = null
            var epg: String? = null
            var cat: String? = null
            var cats = emptyList<String>()
            var archive = false
            var archiveDays: Int? = null
            var streamProvider: String? = null
            var streamSourceName: String? = null
            var streamFormat: String? = null
            var streamStatus: String? = null
            var backupCount = 0
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "stream_id" -> id = scalar(r)?.toLongValue()
                    "num" -> num = scalar(r)?.toLongValue()?.toInt()
                    "name" -> name = scalar(r)?.trim()
                    "stream_icon" -> icon = scalar(r)?.trim()?.ifEmpty { null }
                    "epg_channel_id" -> epg = scalar(r)?.trim()?.ifEmpty { null }
                    "category_id" -> cat = scalar(r)?.ifEmpty { null }
                    "category_ids" -> cats = idList(r)
                    "tv_archive" -> archive = scalar(r).let { it == "1" || it.equals("true", ignoreCase = true) }
                    "tv_archive_duration" -> archiveDays = scalar(r)?.toLongValue()?.toInt()
                    "stream_provider" -> streamProvider = scalar(r)?.trim()?.ifEmpty { null }
                    "stream_source_name" -> streamSourceName = scalar(r)?.trim()?.ifEmpty { null }
                    "stream_format" -> streamFormat = scalar(r)?.trim()?.ifEmpty { null }
                    "stream_status" -> streamStatus = scalar(r)?.trim()?.ifEmpty { null }
                    "backup_count" -> backupCount = scalar(r)?.toLongValue()?.toInt() ?: 0
                    else -> r.skipValue()
                }
            }
            r.endObject()
            val streamId = id ?: continue
            // Newer panels list every group of a stream in category_ids; some leave category_id empty then.
            val primary = cat ?: cats.firstOrNull()
            val others = cats.filter { it != primary }.distinct()
            onStream(
                XtreamLiveStream(
                    streamId, num, name?.ifEmpty { null } ?: "Channel $streamId", icon, epg, primary, archive, archiveDays, others,
                    streamProvider = streamProvider, streamSourceName = streamSourceName, streamFormat = streamFormat,
                    streamStatus = streamStatus, backupCount = backupCount,
                ),
            )
            count++
        }
        r.endArray()
        return count
    }

    /** Parses `action=get_stream_backups&stream_id={id}` response into fresh primary + backups health info. */
    fun streamBackups(src: BufferedSource): XtreamBackupInfo? {
        val r = xtreamReader(src)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return null
        var streamId: String? = null
        var backupVisibility: String? = null
        var primary: StreamMeta? = null
        val backups = ArrayList<BackupStream>()

        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "stream_id", "channel_id", "id" -> streamId = scalar(r)
                "backup_visibility", "backupVisibility" -> backupVisibility = scalar(r)
                "streams" -> if (r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                    r.beginArray()
                    var idx = 0
                    while (r.hasNext()) {
                        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); continue }
                        var role: String? = null
                        var priority: Int? = null
                        var id: String? = null
                        var provider: String? = null
                        var name: String? = null
                        var format: String? = null
                        var status: String? = null
                        var latencyMs: Int? = null
                        var isSaturated = false
                        var uri: String? = null
                        r.beginObject()
                        while (r.hasNext()) {
                            when (r.nextName()) {
                                "role" -> role = scalar(r)
                                "priority" -> priority = scalar(r)?.toLongValue()?.toInt()
                                "id", "stream_id", "channel_id" -> id = scalar(r)
                                "provider", "stream_provider", "provider_name" -> provider = scalar(r)?.ifBlank { null }
                                "name", "stream_name", "stream_source_name" -> name = scalar(r)?.ifBlank { null }
                                "format", "stream_format" -> format = scalar(r)?.ifBlank { null }?.uppercase()
                                "status", "stream_status" -> status = scalar(r)?.ifBlank { null }?.uppercase()
                                "latency_ms", "latencyMs" -> latencyMs = scalar(r)?.toLongValue()?.toInt()
                                "is_saturated", "isSaturated" -> isSaturated = scalar(r).let { it == "1" || it.equals("true", ignoreCase = true) }
                                "uri", "url", "stream_url" -> uri = scalar(r)?.ifBlank { null }
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                        val isPrimaryEntry = role.equals("primary", ignoreCase = true) || (role == null && idx == 0 && (priority ?: 0) == 0)
                        if (isPrimaryEntry) {
                            primary = StreamMeta(id, provider, name, format, status, latencyMs, isSaturated)
                        } else if (!uri.isNullOrBlank()) {
                            val p = priority ?: idx.coerceAtLeast(1)
                            backups += BackupStream(p, id ?: "backup_$p", provider, name, format, status, latencyMs, uri, isSaturated)
                        }
                        idx++
                    }
                    r.endArray()
                } else r.skipValue()
                else -> r.skipValue()
            }
        }
        r.endObject()
        val sid = streamId ?: primary?.id ?: return null
        return XtreamBackupInfo(sid, backupVisibility, primary, backups.sortedBy { it.priority })
    }

    /** Parses `action=get_short_epg` or `action=get_simple_data_table`, Base64-decoding UTF-8 `title` and `description`. */
    fun epgListings(src: BufferedSource): List<XtreamEpgListing> {
        val r = xtreamReader(src)
        if (r.peek() != JsonReader.Token.BEGIN_OBJECT) return emptyList()
        val out = ArrayList<XtreamEpgListing>()
        r.beginObject()
        while (r.hasNext()) {
            if (r.nextName() == "epg_listings" && r.peek() == JsonReader.Token.BEGIN_ARRAY) {
                r.beginArray()
                while (r.hasNext()) {
                    if (r.peek() != JsonReader.Token.BEGIN_OBJECT) { r.skipValue(); continue }
                    var id: String? = null
                    var epgId: String? = null
                    var titleRaw: String? = null
                    var descRaw: String? = null
                    var startSec: Long? = null
                    var stopSec: Long? = null
                    var startStr: String? = null
                    var endStr: String? = null
                    var hasArchive = false
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "id" -> id = scalar(r)
                            "epg_id" -> epgId = scalar(r)
                            "title" -> titleRaw = scalar(r)
                            "description" -> descRaw = scalar(r)
                            "start_timestamp" -> startSec = scalar(r)?.toLongValue()
                            "stop_timestamp" -> stopSec = scalar(r)?.toLongValue()
                            "start" -> startStr = scalar(r)
                            "end" -> endStr = scalar(r)
                            "has_archive" -> hasArchive = scalar(r).let { it == "1" || it.equals("true", ignoreCase = true) }
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                    val startMs = startSec?.times(1000L) ?: StreamForgeUrls.parseIsoUtcMs(startStr) ?: continue
                    val stopMs = stopSec?.times(1000L) ?: StreamForgeUrls.parseIsoUtcMs(endStr) ?: continue
                    val title = decodeBase64Utf8(titleRaw).orEmpty()
                    val desc = decodeBase64Utf8(descRaw)?.ifBlank { null }
                    out += XtreamEpgListing(id, epgId, title, desc, startMs, stopMs, hasArchive)
                }
                r.endArray()
            } else {
                r.skipValue()
            }
        }
        r.endObject()
        return out
    }

    private fun decodeBase64Utf8(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return raw.trim().decodeBase64()?.utf8() ?: raw
    }

    /** Reads any scalar as a string; objects/arrays are skipped and read as null. */
    private fun scalar(r: JsonReader): String? = when (r.peek()) {
        JsonReader.Token.STRING, JsonReader.Token.NUMBER -> r.nextString()
        JsonReader.Token.BOOLEAN -> r.nextBoolean().toString()
        JsonReader.Token.NULL -> r.nextNull<Unit>().let { null }
        else -> { r.skipValue(); null }
    }

    /** A list of ids: a JSON array, or text such as "[1,7]" or "1,7" (panels send all three). */
    private fun idList(r: JsonReader): List<String> {
        val raw = if (r.peek() == JsonReader.Token.BEGIN_ARRAY) stringArray(r) else scalar(r)?.trim('[', ']', ' ')?.split(',').orEmpty()
        return raw.map { it.trim().trim('"').trim() }.filter { it.isNotEmpty() }
    }

    private fun stringArray(r: JsonReader): List<String> {
        if (r.peek() != JsonReader.Token.BEGIN_ARRAY) { r.skipValue(); return emptyList() }
        val out = ArrayList<String>()
        r.beginArray()
        while (r.hasNext()) scalar(r)?.let { out += it }
        r.endArray()
        return out
    }

    private fun String.toLongValue(): Long? = trim().toLongOrNull() ?: trim().toDoubleOrNull()?.toLong()
}
