package app.tiviate.data.streamforge

import android.content.Context
import android.util.Xml
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tiviate.core.streamforge.ActiveStreamInfo
import app.tiviate.data.ChannelRepository
import app.tiviate.data.SettingsStore
import app.tiviate.data.db.ChannelEntity
import app.tiviate.data.db.Migrations
import app.tiviate.data.db.PlaylistEntity
import app.tiviate.data.db.PlaylistType
import app.tiviate.data.db.TiviateDatabase
import app.tiviate.data.sync.EpgSyncer
import app.tiviate.data.sync.PlaylistSyncer
import app.tiviate.player.StreamForgeMetaInterceptor
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StreamForgeIntegrationTest {

    private lateinit var context: Context
    private lateinit var db: TiviateDatabase
    private lateinit var settings: SettingsStore
    private lateinit var store: StreamForgeStore
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private lateinit var client: StreamForgeClient
    private lateinit var testScope: CoroutineScope
    private lateinit var tempDir: File
    private var nowMs = 1_798_403_400_000L // 2026-12-27T20:30:00Z

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "sf-test-${UUID.randomUUID()}").apply { mkdirs() }
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        db = Room.inMemoryDatabaseBuilder(context, TiviateDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settings = SettingsStore.forFile(File(tempDir, "settings.preferences_pb"))
        store = StreamForgeStore(
            store = PreferenceDataStoreFactory.create(scope = testScope) { File(tempDir, "sf.preferences_pb") },
            crypto = object : StreamForgeStore.SecretBox {
                override fun encrypt(plain: String): String = "enc:$plain"
                override fun decrypt(stored: String): String? = stored.removePrefix("enc:")
            },
            defaultDeviceName = { "Test Android TV" },
            defaultDeviceType = { "ANDROID_TV" },
        )
        server = MockWebServer()
        server.start()
        http = OkHttpClient()
        client = StreamForgeClient(http)
    }

    @After
    fun tearDown() {
        testScope.cancel()
        runCatching { server.shutdown() }
        runCatching { db.close() }
        runCatching { tempDir.deleteRecursively() }
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    private fun syncManager(
        syncChannels: suspend (Long) -> Unit = {},
        syncEpg: suspend (Long) -> Unit = {},
    ): StreamForgeSyncManager = StreamForgeSyncManager(
        db = db,
        store = store,
        client = client,
        settings = settings,
        syncPlaylistChannels = syncChannels,
        syncPlaylistEpg = syncEpg,
        clock = { nowMs },
    )

    private fun sampleChannel(
        playlistId: Long,
        stableKey: String,
        name: String,
        streamUrl: String,
        sfChannelId: String,
    ) = ChannelEntity(
        playlistId = playlistId,
        stableKey = stableKey,
        number = 1,
        name = name,
        groupName = "Sports",
        logoUrl = null,
        streamUrl = streamUrl,
        tvgId = "espn.us",
        tvgName = name,
        userAgent = null,
        referrer = null,
        epgRef = null,
        logoFallback = null,
        catchupDays = 7,
        sortIndex = 0,
        syncStamp = nowMs,
        streamForgeChannelId = sfChannelId,
    )

    // ---- 1. Pairing: WebSocket Primary, Polling Fallback, PIN Expiry/404 Refresh, Durable Fingerprint ----

    @Test
    fun pairingSucceedsOverWebSocketAndPreservesDurableFingerprintAcrossUnpair() = runBlocking {
        val base = baseUrl()
        val fp1 = store.getOrCreateFingerprint()
        assertTrue(fp1.isNotBlank())

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v1/devices/pair/request") -> MockResponse().setResponseCode(200).setBody(
                        """{"pairingPin":"849201","pairingSecret":"sec_ws_1","expiresAt":"2026-12-27T20:35:00.000Z"}""",
                    )
                    path.startsWith("/api/v1/devices/pair/subscribe") -> MockResponse().withWebSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send(
                                    """
                                    {
                                      "type": "DEVICE_PAIRED",
                                      "deviceId": "dev_ws_1",
                                      "deviceJwt": "jwt_ws_secret",
                                      "playlistToken": "tok_ws_1",
                                      "playlistName": "Sports WS",
                                      "status": "PAIRED",
                                      "playlists": [
                                        {
                                          "id": "vp_ws",
                                          "name": "Sports WS",
                                          "token": "tok_ws_1",
                                          "isActive": true,
                                          "isPrimary": true,
                                          "displayOrder": 0,
                                          "outputMode": "PROXY",
                                          "backupVisibility": "FULL",
                                          "pinProtected": false,
                                          "playlistUrl": "$base/get.php?token=tok_ws_1",
                                          "epgUrl": "$base/xmltv.php?token=tok_ws_1"
                                        }
                                      ]
                                    }
                                    """.trimIndent(),
                                )
                            }
                        },
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val sync = syncManager()
        val mgr = StreamForgePairingManager(
            client = client,
            store = store,
            onConfirmed = { url, conf -> sync.applyPairedPlaylists(url, conf.playlists) },
            clock = { nowMs },
            pollIntervalMs = 50L,
        )
        mgr.start(testScope, base)

        var state = mgr.state.value
        val deadline = System.currentTimeMillis() + 5_000L
        while (state !is StreamForgePairingManager.State.Paired && System.currentTimeMillis() < deadline) {
            delay(25)
            state = mgr.state.value
        }
        assertTrue("Expected Paired state, got $state", state is StreamForgePairingManager.State.Paired)
        val cfg = store.current()
        assertTrue(cfg.isPaired)
        assertEquals("dev_ws_1", cfg.deviceId)
        assertEquals("jwt_ws_secret", cfg.deviceJwt)

        // Unpairing clears JWT/deviceId but NEVER regenerates hardwareFingerprint.
        sync.unpair()
        assertFalse(store.current().isPaired)
        assertEquals(fp1, store.getOrCreateFingerprint())
    }

    @Test
    fun pairingFallsBackToPollingOnWsFailureAndRefreshesPinOn404() = runBlocking {
        val base = baseUrl()
        val pairRequests = AtomicInteger(0)
        val statusPolls = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v1/devices/pair/request") -> {
                        val n = pairRequests.incrementAndGet()
                        val pin = if (n == 1) "111222" else "333444"
                        MockResponse().setResponseCode(200).setBody(
                            """{"pairingPin":"$pin","pairingSecret":"sec_$n","expiresAt":"2026-12-27T20:35:00.000Z"}""",
                        )
                    }
                    // Reject WS upgrade to force HTTP polling fallback.
                    path.startsWith("/api/v1/devices/pair/subscribe") -> MockResponse().setResponseCode(503)
                    path.startsWith("/api/v1/devices/pair/status") -> {
                        val count = statusPolls.incrementAndGet()
                        when {
                            path.contains("pin=111222") -> MockResponse().setResponseCode(404) // expired -> triggers fresh PIN
                            count == 2 -> MockResponse().setResponseCode(200).setBody("""{"isPaired":false}""")
                            else -> MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "isPaired": true,
                                  "deviceId": "dev_poll_1",
                                  "deviceJwt": "jwt_poll_secret",
                                  "playlistToken": "tok_poll_1",
                                  "playlistName": "Polled List",
                                  "status": "PAIRED"
                                }
                                """.trimIndent(),
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val sync = syncManager()
        val mgr = StreamForgePairingManager(
            client = client,
            store = store,
            onConfirmed = { url, conf -> sync.applyPairedPlaylists(url, conf.playlists) },
            clock = { nowMs },
            pollIntervalMs = 40L,
        )
        mgr.start(testScope, base)

        val deadline = System.currentTimeMillis() + 5_000L
        while (mgr.state.value !is StreamForgePairingManager.State.Paired && System.currentTimeMillis() < deadline) {
            delay(25)
        }
        assertTrue("Expected Paired via polling, got ${mgr.state.value}", mgr.state.value is StreamForgePairingManager.State.Paired)
        assertTrue("Should have requested a refreshed PIN after 404", pairRequests.get() >= 2)
        assertEquals("jwt_poll_secret", store.current().deviceJwt)
    }

    // ---- 2. devices/me Reconciliation, Token Rotation Preserving State, Disabled/Empty, 401 vs 5xx ----

    @Test
    fun deviceSyncPreservesRoomIdFavoritesOnTokenRotationAndHandlesDisabledAndAuthErrors() = runBlocking {
        val base = baseUrl()
        store.savePairing(serverUrl = base, deviceId = "dev_1", deviceJwt = "jwt_1", deviceName = "Living Room TV", pairedAtMs = nowMs)

        val currentToken = CopyOnWriteArrayList<String>().apply { add("tok_v1") }
        val responseMode = CopyOnWriteArrayList<String>().apply { add("normal") }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/api/v1/devices/me") {
                    assertEquals("Bearer jwt_1", request.getHeader("Authorization"))
                    return when (responseMode.last()) {
                        "normal" -> {
                            val tok = currentToken.last()
                            MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "deviceId": "dev_1",
                                  "deviceName": "Living Room TV",
                                  "deviceType": "ANDROID_TV",
                                  "isPaired": true,
                                  "playlists": [
                                    { "id": "vp_b", "name": "Kids", "token": "", "isActive": false, "isPrimary": false, "displayOrder": 1, "outputMode": "DIRECT", "backupVisibility": "STREAM_ONLY", "pinProtected": true, "playlistUrl": null, "epgUrl": null },
                                    { "id": "vp_a", "name": "Main Sports", "token": "$tok", "isActive": true, "isPrimary": true, "displayOrder": 0, "outputMode": "PROXY", "backupVisibility": "FULL", "pinProtected": false, "playlistUrl": "$base/get.php?token=$tok", "epgUrl": "$base/xmltv.php?token=$tok" }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        }
                        "empty" -> MockResponse().setResponseCode(200).setBody(
                            """{"deviceId":"dev_1","isPaired":true,"playlists":[]}""",
                        )
                        "503" -> MockResponse().setResponseCode(503).setBody("upstream down")
                        "401" -> MockResponse().setResponseCode(401).setBody("revoked")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val sync = syncManager()
        val out1 = sync.syncDevice(force = true, refreshAllContent = false)
        assertTrue(out1 is StreamForgeSyncManager.DeviceSyncOutcome.Synced)
        val all1 = db.playlists().streamForgeAll()
        assertEquals(listOf("vp_a", "vp_b"), all1.map { it.streamForgeId }) // displayOrder sorted
        val mainRoomId = all1[0].id
        assertTrue(all1[0].enabled)
        assertFalse(all1[1].enabled)
        assertTrue(all1[1].streamForgePinProtected)

        // Insert a channel + favorite on vp_a
        db.channels().insertAll(listOf(sampleChannel(mainRoomId, "sf:ch_1", "ESPN", "$base/live/tok_v1/ch_1.m3u8", "ch_1")))
        db.favorites().toggle(mainRoomId, "sf:ch_1", nowMs)

        // Rotate token tok_v1 -> tok_v2: MUST keep same Room playlist ID, channels, and favorites, rewriting URLs.
        currentToken.add("tok_v2")
        val out2 = sync.syncDevice(force = true, refreshAllContent = false)
        assertTrue(out2 is StreamForgeSyncManager.DeviceSyncOutcome.Synced)
        val mainAfter = db.playlists().byStreamForgeId("vp_a")!!
        assertEquals(mainRoomId, mainAfter.id)
        assertEquals("tok_v2", mainAfter.streamForgeToken)
        assertEquals("$base/live/tok_v2/ch_1.m3u8", db.channels().byKey(mainRoomId, "sf:ch_1")!!.streamUrl)
        assertTrue(db.favorites().isFavorite(mainRoomId, "sf:ch_1"))

        // Empty playlists: device stays paired, noActivePlaylists = true.
        responseMode.add("empty")
        val outEmpty = sync.syncDevice(force = true, refreshAllContent = false)
        assertTrue(outEmpty is StreamForgeSyncManager.DeviceSyncOutcome.Synced)
        assertEquals(0, (outEmpty as StreamForgeSyncManager.DeviceSyncOutcome.Synced).activeCount)
        assertTrue(store.current().isPaired)
        assertTrue(store.current().noActivePlaylists)

        // 503 transient failure: MUST NOT clear deviceJwt or unpair.
        responseMode.add("503")
        val out503 = sync.syncDevice(force = true, refreshAllContent = false)
        assertTrue(out503 is StreamForgeSyncManager.DeviceSyncOutcome.TransientFailure)
        assertTrue(store.current().isPaired)
        assertEquals("jwt_1", store.current().deviceJwt)

        // 401 from devices/me: MUST clear deviceJwt and emit unpaired.
        responseMode.add("401")
        val out401 = sync.syncDevice(force = true, refreshAllContent = false)
        assertTrue(out401 is StreamForgeSyncManager.DeviceSyncOutcome.Unpaired)
        assertFalse(store.current().isPaired)
        assertEquals("", store.current().deviceJwt)
    }

    // ---- 3. Conditional If-None-Match -> 304 Not Modified & Self-Healing 401 Token Rotation ----

    @Test
    fun conditionalEtag304SkipsReparsingAndSelfHealing401RecoversOnM3uAndXmltv() = runBlocking {
        val base = baseUrl()
        store.savePairing(serverUrl = base, deviceId = "dev_etag", deviceJwt = "jwt_etag", deviceName = "TV", pairedAtMs = nowMs)

        val m3uEtag = """W/"m3u-v1""""
        val epgEtag = """W/"epg-v1""""
        val m3uRequests = CopyOnWriteArrayList<RecordedRequest>()
        val epgRequests = CopyOnWriteArrayList<RecordedRequest>()
        val validToken = CopyOnWriteArrayList<String>().apply { add("tok_old") }

        val m3uBody = """
            #EXTM3U url-tvg="$base/xmltv.php?token=tok_old"
            #EXT-X-BACKUP-SPEC:VERSION=1
            #EXTINF:-1 tvg-id="espn.us" group-title="Sports" catchup="default" catchup-days="7",ESPN
            #EXT-X-STREAM-META:ID="ch_1",PROVIDER="Alpha",NAME="ESPN UHD",FORMAT="HLS",STATUS="ONLINE",LATENCY-MS=70
            #EXT-X-BACKUP-STREAM:PRIORITY=1,ID="b_1",PROVIDER="Beta",NAME="ESPN Backup",FORMAT="MPEGTS",STATUS="ONLINE",LATENCY-MS=110,URI="$base/live/tok_old/ch_1.ts?backup=b_1"
            $base/live/tok_old/ch_1.m3u8
        """.trimIndent()

        val xmltvBody = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="espn.us"><display-name>ESPN</display-name></channel>
              <programme start="20261227200000 +0000" stop="20261227210000 +0000" channel="espn.us">
                <title>SportsCenter</title>
              </programme>
            </tv>
        """.trimIndent()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/v1/devices/me" -> {
                        val tok = validToken.last()
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "deviceId": "dev_etag",
                              "isPaired": true,
                              "playlists": [
                                {
                                  "id": "vp_1",
                                  "name": "SF List",
                                  "token": "$tok",
                                  "isActive": true,
                                  "isPrimary": true,
                                  "displayOrder": 0,
                                  "outputMode": "PROXY",
                                  "backupVisibility": "FULL",
                                  "pinProtected": false,
                                  "playlistUrl": "$base/get.php?token=$tok",
                                  "epgUrl": "$base/xmltv.php?token=$tok"
                                }
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                    path.startsWith("/get.php") -> {
                        m3uRequests.add(request)
                        if (!path.contains("token=${validToken.last()}")) {
                            return MockResponse().setResponseCode(401)
                        }
                        if (request.getHeader("If-None-Match") == m3uEtag) {
                            return MockResponse().setResponseCode(304).setHeader("ETag", m3uEtag)
                        }
                        MockResponse().setResponseCode(200).setHeader("ETag", m3uEtag).setBody(m3uBody.replace("tok_old", validToken.last()))
                    }
                    path.startsWith("/xmltv.php") -> {
                        epgRequests.add(request)
                        if (!path.contains("token=${validToken.last()}")) {
                            return MockResponse().setResponseCode(403)
                        }
                        if (request.getHeader("If-None-Match") == epgEtag) {
                            return MockResponse().setResponseCode(304).setHeader("ETag", epgEtag)
                        }
                        MockResponse().setResponseCode(200).setHeader("ETag", epgEtag).setBody(xmltvBody)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val sync = syncManager()
        val playlistSyncer = PlaylistSyncer(
            db = db,
            http = http,
            openLocal = { File(it).inputStream() },
            clock = { nowMs },
            onAuthFailure = { pid -> sync.recoverFromAuthError(pid) },
        )
        val epgSyncer = EpgSyncer(
            db = db,
            http = http,
            newPullParser = { Xml.newPullParser() },
            clock = { nowMs },
            onAuthFailure = { pid -> sync.recoverFromAuthError(pid) },
        )

        sync.syncDevice(force = true, refreshAllContent = false)
        val pid = db.playlists().byStreamForgeId("vp_1")!!.id

        // 1st M3U sync: 200 OK, stores ETag + StreamForge meta + backups
        val res1 = playlistSyncer.sync(pid)
        assertEquals(1, res1.channels)
        assertFalse(res1.notModified)
        assertEquals(m3uEtag, db.playlists().get(pid)!!.playlistEtag)
        val ch = db.channels().allInPlaylist(pid).single()
        assertEquals(1, ch.backupCount)
        assertEquals(7, ch.catchupDays)
        assertEquals("Alpha", ch.parsedStreamMeta()?.provider)

        // 2nd M3U sync: sends If-None-Match -> 304 Not Modified, skips reparsing, preserves channels
        nowMs += 60_000L
        val res2 = playlistSyncer.sync(pid)
        assertTrue(res2.notModified)
        assertEquals(1, res2.channels)
        assertEquals(m3uEtag, m3uRequests.last().getHeader("If-None-Match"))
        assertEquals(1, db.channels().count(pid))

        // 1st EPG sync: 200 OK, stores ETag on auto EPG source, appends format=gz
        epgSyncer.syncForPlaylist(pid)
        assertTrue(epgRequests.last().path.orEmpty().contains("format=gz"))
        assertEquals(epgEtag, db.epg().autoSource(pid)!!.etag)
        assertEquals(1, db.epg().countAllProgrammes())

        // 2nd EPG sync: sends If-None-Match -> 304 Not Modified
        nowMs += 60_000L
        epgSyncer.syncForPlaylist(pid)
        assertEquals(epgEtag, epgRequests.last().getHeader("If-None-Match"))
        assertEquals(1, db.epg().countAllProgrammes())

        // Server rotates token -> next M3U sync gets 401 -> calls devices/me -> updates token -> retries & succeeds!
        validToken.add("tok_rotated")
        db.playlists().setPlaylistEtag(pid, null)
        val resRotated = playlistSyncer.sync(pid)
        assertEquals(1, resRotated.channels)
        assertEquals("tok_rotated", db.playlists().get(pid)!!.streamForgeToken)
        assertTrue(db.channels().allInPlaylist(pid).single().streamUrl.contains("tok_rotated"))
    }

    // ---- 4. Server-Synced Favorites (Optimistic + Revert) & Parental PIN Gate ----

    @Test
    fun favoritesSyncOptimisticallyAndRevertOnFailureAndParentalPinVerifies() = runBlocking {
        val base = baseUrl()
        store.savePairing(serverUrl = base, deviceId = "dev_fav", deviceJwt = "jwt_fav", deviceName = "TV", pairedAtMs = nowMs)

        val favShouldFail = CopyOnWriteArrayList<Boolean>().apply { add(false) }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/v1/devices/me/favorites" -> {
                        if (favShouldFail.last()) MockResponse().setResponseCode(500)
                        else MockResponse().setResponseCode(200).setBody("""{"success":true,"channelId":"ch_1","isFavorite":true}""")
                    }
                    path == "/api/v1/tv/verify-pin" -> {
                        val body = request.body.readUtf8()
                        if (body.contains(""""pin":"1234"""")) {
                            MockResponse().setResponseCode(200).setBody("""{"valid":true,"pinProtected":true}""")
                        } else {
                            MockResponse().setResponseCode(403).setBody("""{"valid":false,"error":"Incorrect parental PIN"}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val pid = db.playlists().insert(
            PlaylistEntity(
                name = "Locked SF",
                type = PlaylistType.STREAMFORGE,
                url = "$base/get.php?token=tok_pin",
                streamForgeId = "vp_pin",
                streamForgeToken = "tok_pin",
                streamForgePinProtected = true,
            ),
        )
        db.channels().insertAll(listOf(sampleChannel(pid, "sf:ch_1", "HBO", "$base/live/tok_pin/ch_1.m3u8", "ch_1")))

        val sync = syncManager()
        val channelRepo = ChannelRepository(db, clock = { nowMs }, onFavoriteSync = sync::syncFavorite)

        // Success case: stays favorited locally
        val added = channelRepo.toggleFavorite(pid, "sf:ch_1")
        assertTrue(added)
        assertTrue(db.favorites().isFavorite(pid, "sf:ch_1"))

        // Server failure case: reverts optimistic local toggle!
        favShouldFail.add(true)
        val toggledBack = channelRepo.toggleFavorite(pid, "sf:ch_1")
        assertTrue("Should revert to true when server returns 500", toggledBack)
        assertTrue(db.favorites().isFavorite(pid, "sf:ch_1"))

        // Parental PIN gate: wrong PIN -> Invalid & stays locked; right PIN -> Valid & unlocks for session
        val playlist = db.playlists().get(pid)!!
        assertTrue(sync.requiresPinGate(playlist))
        val badRes = sync.verifyPlaylistPin(playlist, "9999")
        assertTrue(badRes is StreamForgeClient.PinVerifyResult.Invalid)
        assertEquals("Incorrect parental PIN", (badRes as StreamForgeClient.PinVerifyResult.Invalid).error)
        assertTrue(sync.requiresPinGate(playlist))

        val okRes = sync.verifyPlaylistPin(playlist, "1234")
        assertTrue(okRes is StreamForgeClient.PinVerifyResult.Valid)
        assertFalse(sync.requiresPinGate(playlist))
    }

    // ---- 5. StreamForgeMetaInterceptor: 302 Redirect Headers, 200 Headers, HLS Directive Fallback ----

    @Test
    fun metaInterceptorCapturesHeadersOn302RedirectAnd200AndHlsDirectiveFallback() {
        val captured = CopyOnWriteArrayList<ActiveStreamInfo>()
        val authCodes = CopyOnWriteArrayList<Int>()
        val meta = StreamForgeMetaInterceptor(
            onActiveStream = { captured.add(it) },
            onAuthError = { code, _ -> authCodes.add(code) },
        )
        val testHttp = OkHttpClient.Builder()
            .addNetworkInterceptor(meta.headerInterceptor)
            .addInterceptor(meta.manifestInterceptor)
            .build()

        val base = baseUrl()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/direct" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "$base/upstream")
                        .setHeader("X-Stream-Role", "backup")
                        .setHeader("X-Stream-Priority", "1")
                        .setHeader("X-Stream-Provider", "Direct%20Provider")
                        .setHeader("X-Stream-Name", "ESPN%20Direct")
                        .setHeader("X-Stream-Format", "HLS")
                        .setHeader("X-Stream-Failover", "pre-route")
                    "/upstream" -> MockResponse().setResponseCode(200).setBody("ok")
                    "/hls-fallback.m3u8" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody("#EXTM3U\n#EXT-X-ACTIVE-STREAM:ROLE=\"backup\",PRIORITY=2,ID=\"ch_b2\",PROVIDER=\"HLS Beta\",NAME=\"ESPN HLS\",FORMAT=\"HLS\",FAILOVER=\"runtime\"\nseg.ts\n")
                    "/expired" -> MockResponse().setResponseCode(401)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        testHttp.newCall(Request.Builder().url("$base/direct").build()).execute().use { it.body.string() }
        assertEquals(1, captured.size)
        assertEquals("Direct Provider", captured[0].provider)
        assertEquals("ESPN Direct", captured[0].name)
        assertTrue(captured[0].isBackup)

        captured.clear()
        testHttp.newCall(Request.Builder().url("$base/hls-fallback.m3u8").build()).execute().use { resp ->
            val body = resp.body.string()
            assertTrue("Peeking must not consume response body", body.contains("seg.ts"))
        }
        assertEquals(1, captured.size)
        assertEquals("HLS Beta", captured[0].provider)
        assertEquals(2, captured[0].priority)

        testHttp.newCall(Request.Builder().url("$base/expired").build()).execute().use { it.body.string() }
        assertEquals(listOf(401), authCodes.toList())
    }

    // ---- 6. Migration 13 -> 14 Registration Sanity Check ----

    @Test
    fun migration13To14IsRegisteredInMigrationsAll() {
        val m = Migrations.ALL.firstOrNull { it.startVersion == 13 && it.endVersion == 14 }
        assertNotNull("MIGRATION_13_14 must be registered in Migrations.ALL", m)
    }

    // ---- 7. Configuring / Updating StreamForge Host ----

    @Test
    fun updateServerHostSavesUnpairedAndRewritesUrlsWhenPaired() = runBlocking {
        val sync = syncManager()

        // Invalid host is rejected cleanly
        val bad = sync.updateServerHost("   ")
        assertTrue(bad is StreamForgeSyncManager.HostUpdateOutcome.InvalidHost)

        // Configuring host before pairing saves normalized URL
        val unpaired = sync.updateServerHost("192.168.1.50:3000/")
        assertTrue(unpaired is StreamForgeSyncManager.HostUpdateOutcome.SavedUnpaired)
        assertEquals("http://192.168.1.50:3000", store.current().serverUrl)

        // When paired, changing host rewrites playlist, channel, backup, and EPG URLs while preserving Room ID & favorites
        val newBase = baseUrl()
        val oldBase = "http://192.168.1.50:3000"
        store.savePairing(serverUrl = oldBase, deviceId = "dev_host", deviceJwt = "jwt_host", deviceName = "TV", pairedAtMs = nowMs)
        val pid = db.playlists().insert(
            PlaylistEntity(
                name = "Sports",
                type = PlaylistType.STREAMFORGE,
                url = "$oldBase/get.php?token=tok_h",
                epgUrl = "$oldBase/xmltv.php?token=tok_h",
                streamForgeId = "vp_h",
                streamForgeToken = "tok_h",
            ),
        )
        db.channels().insertAll(
            listOf(
                sampleChannel(pid, "sf:ch_h", "ESPN", "$oldBase/live/tok_h/ch_h.m3u8", "ch_h").copy(
                    backupsJson = app.tiviate.core.streamforge.StreamForgeJson.encodeBackups(
                        listOf(
                            app.tiviate.core.streamforge.BackupStream(
                                priority = 1,
                                id = "b_h",
                                provider = "Beta",
                                name = "Backup",
                                format = "MPEGTS",
                                status = "ONLINE",
                                latencyMs = 90,
                                uri = "$oldBase/live/tok_h/ch_h.ts?backup=b_h",
                            ),
                        ),
                    ),
                    backupCount = 1,
                ),
            ),
        )
        db.favorites().toggle(pid, "sf:ch_h", nowMs)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/devices/me") {
                    return MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "deviceId": "dev_host",
                          "isPaired": true,
                          "playlists": [
                            {
                              "id": "vp_h",
                              "name": "Sports",
                              "token": "tok_h",
                              "isActive": true,
                              "isPrimary": true,
                              "displayOrder": 0,
                              "outputMode": "PROXY",
                              "backupVisibility": "FULL",
                              "pinProtected": false,
                              "playlistUrl": "$newBase/get.php?token=tok_h",
                              "epgUrl": "$newBase/xmltv.php?token=tok_h"
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val updated = sync.updateServerHost(newBase)
        assertTrue("Expected UpdatedAndSynced, got $updated", updated is StreamForgeSyncManager.HostUpdateOutcome.UpdatedAndSynced)
        assertEquals(newBase, store.current().serverUrl)
        val plAfter = db.playlists().get(pid)!!
        assertEquals("$newBase/get.php?token=tok_h", plAfter.url)
        val chAfter = db.channels().byKey(pid, "sf:ch_h")!!
        assertEquals("$newBase/live/tok_h/ch_h.m3u8", chAfter.streamUrl)
        assertEquals("$newBase/live/tok_h/ch_h.ts?backup=b_h", chAfter.parsedBackups().single().uri)
        assertTrue(db.favorites().isFavorite(pid, "sf:ch_h"))
    }
}
