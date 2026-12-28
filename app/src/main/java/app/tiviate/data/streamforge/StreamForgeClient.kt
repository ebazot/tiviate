package app.tiviate.data.streamforge

import app.tiviate.core.streamforge.DeviceMeResponse
import app.tiviate.core.streamforge.EpgGuideResponse
import app.tiviate.core.streamforge.PairingChallenge
import app.tiviate.core.streamforge.PairingConfirmation
import app.tiviate.core.streamforge.PinVerifyResponse
import app.tiviate.core.streamforge.StreamForgeJson
import app.tiviate.core.streamforge.StreamForgeUrls
import app.tiviate.core.streamforge.XtreamBackupInfo
import app.tiviate.core.streamforge.XtreamEpgListing
import app.tiviate.core.xtream.XtreamCredentials
import app.tiviate.core.xtream.XtreamJson
import app.tiviate.core.xtream.XtreamUrls
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer

/**
 * HTTP & WebSocket client for all StreamForge device, TV guide, favorites, PIN, and Xtream extension endpoints.
 *
 * OkHttp automatically sends `Accept-Encoding: gzip` and transparently decompresses gzip responses
 * without breaking raw streams when servers compress responses >= 1 KB.
 */
class StreamForgeClient(
    private val http: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val wsHttp: OkHttpClient by lazy {
        http.newBuilder()
            .pingInterval(25, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    sealed interface PairPollResult {
        data object Pending : PairPollResult
        data class Paired(val confirmation: PairingConfirmation) : PairPollResult
        data object Expired : PairPollResult
        data class Error(val message: String, val code: Int? = null) : PairPollResult
    }

    sealed interface DeviceMeResult {
        data class Success(val response: DeviceMeResponse) : DeviceMeResult
        data class Unauthorized(val code: Int) : DeviceMeResult
        data class TransientError(val message: String, val code: Int? = null) : DeviceMeResult
    }

    sealed interface FavoriteResult {
        data class Success(val isFavorite: Boolean?) : FavoriteResult
        data class Unauthorized(val code: Int) : FavoriteResult
        data class Error(val message: String, val code: Int? = null) : FavoriteResult
    }

    sealed interface PinVerifyResult {
        data object Valid : PinVerifyResult
        data class Invalid(val error: String) : PinVerifyResult
        data class Unauthorized(val code: Int) : PinVerifyResult
        data class Error(val message: String, val code: Int? = null) : PinVerifyResult
    }

    sealed interface EpgGuideResult {
        data class Success(val response: EpgGuideResponse) : EpgGuideResult
        data class Unauthorized(val code: Int) : EpgGuideResult
        data class Error(val message: String, val code: Int? = null) : EpgGuideResult
    }

    @Throws(IOException::class)
    fun requestPairing(
        baseUrl: String,
        hardwareFingerprint: String,
        deviceName: String,
        deviceType: String,
    ): PairingChallenge {
        val body = StreamForgeJson.encodePairingRequest(hardwareFingerprint, deviceName, deviceType).toRequestBody(JSON)
        val req = Request.Builder()
            .url(StreamForgeUrls.pairRequestUrl(baseUrl))
            .post(body)
            .header("Accept", "application/json")
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) {
                throw IOException("Pairing request failed: HTTP ${res.code}")
            }
            return StreamForgeJson.parsePairingChallenge(res.body.source(), clock())
                ?: throw IOException("Invalid pairing response from server")
        }
    }

    fun openPairingWebSocket(
        baseUrl: String,
        pin: String,
        secret: String,
        onOpen: () -> Unit = {},
        onPaired: (PairingConfirmation) -> Unit,
        onExpired: () -> Unit,
        onDisconnected: (String?) -> Unit,
    ): WebSocket {
        val req = Request.Builder()
            .url(StreamForgeUrls.pairSubscribeWsUrl(baseUrl, pin, secret))
            .build()
        return wsHttp.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val conf = runCatching {
                        StreamForgeJson.parsePairingConfirmation(Buffer().writeUtf8(text))
                    }.getOrNull()
                    if (conf != null) {
                        onPaired(conf)
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    if (code == WS_CLOSE_INVALID_OR_EXPIRED) {
                        onExpired()
                    } else if (code != 1000) {
                        onDisconnected(reason.ifBlank { "WebSocket closed ($code)" })
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (code == WS_CLOSE_INVALID_OR_EXPIRED) {
                        onExpired()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (response?.code == 404 || response?.code == 410) {
                        onExpired()
                    } else {
                        onDisconnected(t.message ?: t.javaClass.simpleName)
                    }
                }
            },
        )
    }

    fun pollPairingStatus(baseUrl: String, pin: String, secret: String): PairPollResult {
        val req = Request.Builder()
            .url(StreamForgeUrls.pairStatusUrl(baseUrl, pin, secret))
            .get()
            .header("Accept", "application/json")
            .build()
        return try {
            http.newCall(req).execute().use { res ->
                when (res.code) {
                    404, 410 -> PairPollResult.Expired
                    in 200..299 -> {
                        val conf = StreamForgeJson.parsePairingConfirmation(res.body.source())
                        if (conf != null) PairPollResult.Paired(conf) else PairPollResult.Pending
                    }
                    else -> PairPollResult.Error("HTTP ${res.code}", res.code)
                }
            }
        } catch (e: IOException) {
            PairPollResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Calls `GET /api/v1/devices/me` with `Authorization: Bearer {deviceJwt}` (never user JWT). */
    fun fetchDeviceMe(baseUrl: String, deviceJwt: String): DeviceMeResult {
        val req = Request.Builder()
            .url(StreamForgeUrls.deviceMeUrl(baseUrl))
            .get()
            .header("Authorization", "Bearer $deviceJwt")
            .header("Accept", "application/json")
            .build()
        return try {
            http.newCall(req).execute().use { res ->
                when (res.code) {
                    401, 403 -> DeviceMeResult.Unauthorized(res.code)
                    in 200..299 -> {
                        val parsed = StreamForgeJson.parseDeviceMe(res.body.source())
                        if (parsed != null) DeviceMeResult.Success(parsed)
                        else DeviceMeResult.TransientError("Malformed devices/me response", res.code)
                    }
                    else -> DeviceMeResult.TransientError("HTTP ${res.code}", res.code)
                }
            }
        } catch (e: IOException) {
            DeviceMeResult.TransientError(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Calls `POST /api/v1/devices/me/favorites` with `Authorization: Bearer {deviceJwt}`. */
    fun setFavorite(
        baseUrl: String,
        deviceJwt: String,
        playlistToken: String,
        channelId: String,
        isFavorite: Boolean?,
    ): FavoriteResult {
        val body = StreamForgeJson.encodeFavoriteRequest(playlistToken, channelId, isFavorite).toRequestBody(JSON)
        val req = Request.Builder()
            .url(StreamForgeUrls.favoritesUrl(baseUrl))
            .post(body)
            .header("Authorization", "Bearer $deviceJwt")
            .header("Accept", "application/json")
            .build()
        return try {
            http.newCall(req).execute().use { res ->
                when (res.code) {
                    401, 403 -> FavoriteResult.Unauthorized(res.code)
                    in 200..299 -> {
                        val (ok, fav) = StreamForgeJson.parseFavoriteSuccess(res.body.source())
                        if (ok) FavoriteResult.Success(fav) else FavoriteResult.Error("Server rejected favorite update", res.code)
                    }
                    else -> FavoriteResult.Error("HTTP ${res.code}", res.code)
                }
            }
        } catch (e: IOException) {
            FavoriteResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Calls `POST /api/v1/tv/verify-pin` (no device JWT sent to TV token endpoint). */
    fun verifyPin(baseUrl: String, playlistToken: String, pin: String): PinVerifyResult {
        val body = StreamForgeJson.encodeVerifyPinRequest(playlistToken, pin).toRequestBody(JSON)
        val req = Request.Builder()
            .url(StreamForgeUrls.verifyPinUrl(baseUrl))
            .post(body)
            .header("Accept", "application/json")
            .build()
        return try {
            http.newCall(req).execute().use { res ->
                when (res.code) {
                    401 -> PinVerifyResult.Unauthorized(res.code)
                    403 -> {
                        val parsed: PinVerifyResponse = runCatching { StreamForgeJson.parseVerifyPin(res.body.source()) }
                            .getOrDefault(PinVerifyResponse(false, true, "Incorrect parental PIN"))
                        PinVerifyResult.Invalid(parsed.error ?: "Incorrect parental PIN")
                    }
                    in 200..299 -> {
                        val parsed = StreamForgeJson.parseVerifyPin(res.body.source())
                        if (parsed.valid) PinVerifyResult.Valid else PinVerifyResult.Invalid(parsed.error ?: "Incorrect parental PIN")
                    }
                    else -> PinVerifyResult.Error("HTTP ${res.code}", res.code)
                }
            }
        } catch (e: IOException) {
            PinVerifyResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Optional windowed JSON EPG guide pagination (`GET /api/v1/tv/epg-guide`). */
    fun fetchEpgGuide(
        baseUrl: String,
        playlistToken: String,
        limit: Int = 150,
        offset: Int = 0,
        includeMeta: Boolean = true,
        group: String? = null,
        search: String? = null,
        favoritesOnly: Boolean = false,
    ): EpgGuideResult {
        val req = Request.Builder()
            .url(StreamForgeUrls.epgGuideUrl(baseUrl, playlistToken, limit, offset, includeMeta, group, search, favoritesOnly))
            .get()
            .header("Accept", "application/json")
            .build()
        return try {
            http.newCall(req).execute().use { res ->
                when (res.code) {
                    401, 403 -> EpgGuideResult.Unauthorized(res.code)
                    in 200..299 -> EpgGuideResult.Success(StreamForgeJson.parseEpgGuide(res.body.source()))
                    else -> EpgGuideResult.Error("HTTP ${res.code}", res.code)
                }
            }
        } catch (e: IOException) {
            EpgGuideResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Lazy live health + backup list lookup for Xtream accounts supporting `stream_backups >= 1`. */
    fun fetchXtreamBackups(creds: XtreamCredentials, streamId: String, userAgent: String? = null): XtreamBackupInfo? {
        val req = Request.Builder()
            .url(XtreamUrls.streamBackups(creds, streamId))
            .get()
            .apply { if (!userAgent.isNullOrBlank()) header("User-Agent", userAgent) }
            .build()
        return runCatching {
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                XtreamJson.streamBackups(res.body.source())
            }
        }.getOrNull()
    }

    /** Xtream `get_short_epg` or `get_simple_data_table` with UTF-8 Base64 decoding. */
    fun fetchXtreamEpg(
        creds: XtreamCredentials,
        streamId: String,
        fullTable: Boolean = false,
        limit: Int = 6,
        userAgent: String? = null,
    ): List<XtreamEpgListing> {
        val url = if (fullTable) XtreamUrls.simpleDataTable(creds, streamId) else XtreamUrls.shortEpg(creds, streamId, limit)
        val req = Request.Builder()
            .url(url)
            .get()
            .apply { if (!userAgent.isNullOrBlank()) header("User-Agent", userAgent) }
            .build()
        return runCatching {
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                XtreamJson.epgListings(res.body.source())
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        const val WS_CLOSE_INVALID_OR_EXPIRED = 4001
    }
}
