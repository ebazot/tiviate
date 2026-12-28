package app.tiviate.core.streamforge

import app.tiviate.core.catchup.Catchup
import app.tiviate.core.m3u.M3uEntry
import app.tiviate.core.m3u.M3uHeader
import app.tiviate.core.m3u.M3uParser
import app.tiviate.core.xtream.XtreamJson
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamForgeCoreTest {

    private fun buf(text: String): Buffer = Buffer().writeUtf8(text)

    // ---- 1. RFC 8216 Attribute-List & M3U8 Backup Extension v1 Parsing ----

    @Test
    fun rfc8216ParsesEscapedQuotesBackslashesCommasAndScalars() {
        val line = """PRIORITY=2,ID="ch_b2",PROVIDER="Beta, Inc.",NAME="US | \"ESPN\" HD\\4K, 60fps",FORMAT="MPEGTS",STATUS="ONLINE",LATENCY-MS=140,UNKNOWN_ATTR="ignored",URI="https://host/live/tok/ch_1.ts?backup=ch_b2&a=1,2""""
        val attrs = Rfc8216Attributes.parse(line)
        assertEquals("2", attrs["PRIORITY"])
        assertEquals("ch_b2", attrs["ID"])
        assertEquals("Beta, Inc.", attrs["PROVIDER"])
        assertEquals("""US | "ESPN" HD\4K, 60fps""", attrs["NAME"])
        assertEquals("MPEGTS", attrs["FORMAT"])
        assertEquals("ONLINE", attrs["STATUS"])
        assertEquals("140", attrs["LATENCY-MS"])
        assertEquals("https://host/live/tok/ch_1.ts?backup=ch_b2&a=1,2", attrs["URI"])
    }

    @Test
    fun m3uParserExtractsBackupSpecMetaOrderedBackupsAndCatchup() {
        val m3u = """
            #EXTM3U url-tvg="https://sf.example.com/xmltv.php?token=tok1"
            #EXT-X-BACKUP-SPEC:VERSION=1
            #EXTINF:-1 tvg-id="espn.us" tvg-chno="1" tvg-name="ESPN" tvg-logo="https://img/espn.png" group-title="Sports" catchup="default" catchup-days="7",ESPN
            #EXT-X-STREAM-META:ID="ch_primary",PROVIDER="Provider, Alpha",NAME="US | \"ESPN\" UHD, 60fps",FORMAT="HLS",STATUS="ONLINE",LATENCY-MS=85,FUTURE_KEY=42
            #EXT-X-BACKUP-STREAM:PRIORITY=2,ID="ch_b2",PROVIDER="Provider Gamma",NAME="ESPN HD Backup",FORMAT="HLS",STATUS="OFFLINE",LATENCY-MS=0,URI="https://sf.example.com/live/tok1/ch_primary.m3u8?backup=ch_b2"
            #EXT-X-BACKUP-STREAM:PRIORITY=3,ID="ch_empty_uri",PROVIDER="Ignored",NAME="No URI",FORMAT="HLS",STATUS="ONLINE",URI=""
            #EXT-X-BACKUP-STREAM:PRIORITY=1,ID="ch_b1",PROVIDER="Provider Beta",NAME="ESPN FHD, [50fps]",FORMAT="MPEGTS",STATUS="ONLINE",LATENCY-MS=140,URI="https://sf.example.com/live/tok1/ch_primary.ts?backup=ch_b1"
            https://sf.example.com/live/tok1/ch_primary.m3u8
            #EXTINF:-1 tvg-id="cnn.us" group-title="News",CNN
            https://sf.example.com/live/tok1/ch_cnn.ts
        """.trimIndent()

        var header: M3uHeader? = null
        val entries = ArrayList<M3uEntry>()
        M3uParser.parse(buf(m3u), onHeader = { header = it }) { entries += it }

        assertEquals(1, header?.backupSpecVersion)
        assertEquals(2, entries.size)

        val espn = entries[0]
        assertEquals("ch_primary", espn.streamForgeChannelId)
        assertEquals(Catchup.STREAMFORGE, espn.catchup)
        assertEquals(7, espn.catchupDays)
        assertNotNull(espn.streamMeta)
        assertEquals("Provider, Alpha", espn.streamMeta?.provider)
        assertEquals("""US | "ESPN" UHD, 60fps""", espn.streamMeta?.name)
        assertEquals("HLS", espn.streamMeta?.format)
        assertEquals("ONLINE", espn.streamMeta?.status)
        assertEquals(85, espn.streamMeta?.latencyMs)

        // Backups sorted by PRIORITY ascending; entry missing non-empty URI is dropped.
        assertEquals(2, espn.backups.size)
        assertEquals(1, espn.backups[0].priority)
        assertEquals("ch_b1", espn.backups[0].id)
        assertEquals("ESPN FHD, [50fps]", espn.backups[0].name)
        assertEquals("MPEGTS", espn.backups[0].format)
        assertEquals(140, espn.backups[0].latencyMs)
        assertEquals(2, espn.backups[1].priority)
        assertEquals("ch_b2", espn.backups[1].id)
        assertEquals("OFFLINE", espn.backups[1].status)

        // Second channel must NOT inherit meta/backups from first channel, and extracts ID from /live/{token}/{id}.ts
        val cnn = entries[1]
        assertNull(cnn.streamMeta)
        assertTrue(cnn.backups.isEmpty())
        assertEquals("ch_cnn", cnn.streamForgeChannelId)
        assertNull(cnn.catchup)
    }

    // ---- 2. Archive / Catch-Up / Timeshift URL Construction ----

    @Test
    fun archiveTimeshiftAndLiveCatchupUrlConstruction() {
        val startMs = StreamForgeUrls.parseIsoUtcMs("2026-12-27T20:30:00.000Z")!!
        val endMs = startMs + 90 * 60_000L + 15_000L // 90m 15s -> ceil = 91 min
        val nowMs = endMs + 600_000L

        val tsUrl = StreamForgeUrls.timeshiftUrl(
            baseUrl = "https://sf.example.com/",
            playlistToken = "tok_abc",
            channelId = "ch_42",
            startMs = startMs,
            endMs = endMs,
        )
        assertEquals(
            "https://sf.example.com/streaming/timeshift.php?token=tok_abc&stream=ch_42&start=2026-12-27:20-30&duration=91",
            tsUrl,
        )

        val utcTsUrl = StreamForgeUrls.timeshiftUtcUrl(
            baseUrl = "https://sf.example.com",
            playlistToken = "tok_abc",
            channelId = "ch_42",
            startMs = startMs,
            nowMs = nowMs,
        )
        assertEquals(
            "https://sf.example.com/streaming/timeshift.php?token=tok_abc&stream=ch_42&utc=${startMs / 1000L}&lutc=${nowMs / 1000L}",
            utcTsUrl,
        )

        val liveCatchup = StreamForgeUrls.liveCatchupUrl(
            liveUrl = "https://sf.example.com/live/tok_abc/ch_42.m3u8",
            startMs = startMs,
            nowMs = nowMs,
            backupId = "ch_b1",
            strict = true,
        )
        assertEquals(
            "https://sf.example.com/live/tok_abc/ch_42.m3u8?utc=${startMs / 1000L}&lutc=${nowMs / 1000L}&backup=ch_b1&strict=1",
            liveCatchup,
        )

        // Catchup.kt integration for Catchup.STREAMFORGE
        assertTrue(Catchup.supported(Catchup.STREAMFORGE, null))
        assertTrue(Catchup.available(Catchup.STREAMFORGE, null, 7, startMs, endMs, nowMs))
        val built = Catchup.urls(
            type = Catchup.STREAMFORGE,
            source = null,
            liveUrl = "https://sf.example.com/live/tok_abc/ch_42.m3u8",
            startMs = startMs,
            endMs = endMs,
            nowMs = nowMs,
        )
        assertEquals(tsUrl, built.first())
        assertTrue(built.any { it.contains("/live/tok_abc/ch_42.m3u8?utc=") })
    }

    // ---- 3. X-Stream-* UTF-8 Percent-Decoding & #EXT-X-ACTIVE-STREAM Parsing ----

    @Test
    fun activeStreamHeadersPercentDecodeUtf8AndPreservePlus() {
        val headers = mapOf(
            "x-stream-channel-id" to "ch_primary",
            "X-Stream-Active-Id" to "ch_b1",
            "X-Stream-Role" to "backup",
            "X-Stream-Priority" to "1",
            "X-Stream-Provider" to "Caf%C3%A9%20TV%20+%20Sports",
            "X-Stream-Name" to "US%20%7C%20ESPN%20UHD%20%5B60fps%5D",
            "X-Stream-Format" to "HLS",
            "X-Stream-Failover" to "pre-route",
            "X-Stream-Failover-Reason" to "upstream_offline%20%28502%29",
        )
        val info = ActiveStreamParser.fromHeaders(headers)
        assertNotNull(info)
        assertEquals("ch_primary", info!!.channelId)
        assertEquals("ch_b1", info.activeId)
        assertTrue(info.isBackup)
        assertTrue(info.isAutomaticFailover)
        assertEquals(1, info.priority)
        assertEquals("Café TV + Sports", info.provider)
        assertEquals("US | ESPN UHD [60fps]", info.name)
        assertEquals("HLS", info.format)
        assertEquals("pre-route", info.failover)
        assertEquals("upstream_offline (502)", info.failoverReason)
        assertEquals("BACKUP #1 • Café TV + Sports — US | ESPN UHD [60fps] (HLS)", ActiveStreamParser.formatOsdBadge(info))
    }

    @Test
    fun activeStreamParsesHlsManifestDirectiveFallback() {
        val manifest = """
            #EXTM3U
            #EXT-X-ACTIVE-STREAM:ROLE="backup",PRIORITY=1,ID="ch_b1",PROVIDER="Provider Beta",NAME="ESPN FHD, [50fps]",FORMAT="HLS",FAILOVER="runtime"
            #EXT-X-VERSION:3
            #EXTINF:6.0,
            seg1.ts
        """.trimIndent()
        val info = ActiveStreamParser.fromHlsManifest(manifest)
        assertNotNull(info)
        assertEquals("backup", info!!.role)
        assertEquals(1, info.priority)
        assertEquals("ch_b1", info.activeId)
        assertEquals("Provider Beta", info.provider)
        assertEquals("ESPN FHD, [50fps]", info.name)
        assertEquals("HLS", info.format)
        assertEquals("runtime", info.failover)
        assertTrue(info.isAutomaticFailover)
    }

    // ---- 4. Failover State Machine ----

    @Test
    fun failoverStateMachineDirectProxyOnceHealthyOrderBoundedNoInfiniteLoop() {
        val sm = StreamFailoverState()
        val backups = listOf(
            BackupStream(priority = 1, id = "b_offline", provider = "Gamma", name = "Offline", format = "HLS", status = "OFFLINE", latencyMs = 0, uri = "https://sf.example.com/live/tok/c1.m3u8?backup=b_offline"),
            BackupStream(priority = 2, id = "b_busy", provider = "Delta", name = "Busy", format = "MPEGTS", status = "ONLINE", latencyMs = 50, isSaturated = true, uri = "https://sf.example.com/live/tok/c1.ts?backup=b_busy"),
            BackupStream(priority = 3, id = "b_healthy", provider = "Beta", name = "Healthy", format = "MPEGTS", status = "ONLINE", latencyMs = 120, isSaturated = false, uri = "https://sf.example.com/live/tok/c1.ts?backup=b_healthy"),
        )
        val initial = sm.reset(
            channelKey = "sf:c1",
            primaryUrl = "https://sf.example.com/live/tok/c1.m3u8",
            primaryMeta = StreamMeta(id = "c1", provider = "Alpha", name = "Primary", format = "HLS", status = "ONLINE", latencyMs = 80),
            backups = backups,
            outputMode = StreamForgePlaylist.OUTPUT_DIRECT,
        )
        // Initial play MUST NOT have strict=1 so server can pre-route/failover immediately
        assertEquals(StreamFailoverState.KEY_PRIMARY, initial.key)
        assertFalse(initial.url.contains("strict=1"))

        // Failure 1 on DIRECT -> retries primary ONCE with proxy=1
        val step1 = sm.nextAfterFailure(allowProxyFallback = true)
        assertNotNull(step1)
        assertTrue(step1!!.isProxyFallback)
        assertTrue(step1.url.contains("proxy=1"))

        // Failure 2 -> prefers healthy non-saturated backup (b_healthy, priority 3) over busy/offline, with strict=1
        val step2 = sm.nextAfterFailure(allowProxyFallback = true)
        assertNotNull(step2)
        assertEquals("b_healthy", step2!!.key)
        assertTrue(step2.url.contains("strict=1"))
        assertEquals("MPEGTS", step2.format)

        // Failure 3 -> busy backup next (not OFFLINE)
        val step3 = sm.nextAfterFailure(allowProxyFallback = false)
        assertNotNull(step3)
        assertEquals("b_busy", step3!!.key)
        assertTrue(step3.url.contains("strict=1"))

        // Failure 4 -> offline backup last resort
        val step4 = sm.nextAfterFailure(allowProxyFallback = false)
        assertNotNull(step4)
        assertEquals("b_offline", step4!!.key)
        assertTrue(step4.url.contains("strict=1"))

        // Failure 5 -> exhausted (returns null, NEVER loops infinitely)
        assertNull(sm.nextAfterFailure(allowProxyFallback = true))
        assertNull(sm.nextAfterFailure(allowProxyFallback = true))

        // Reset on channel change / retry clears failedStreamIds
        val resetInitial = sm.reset(
            channelKey = "sf:c2",
            primaryUrl = "https://sf.example.com/live/tok/c2.m3u8",
            primaryMeta = null,
            backups = backups,
            outputMode = StreamForgePlaylist.OUTPUT_PROXY,
        )
        assertEquals(StreamFailoverState.KEY_PRIMARY, resetInitial.key)
        assertTrue(sm.failedStreamIds.isEmpty())
    }

    // ---- 5. devices/me JSON Normalization & Legacy Fallback ----

    @Test
    fun deviceMeNormalizesDisplayOrderAndSynthesizesLegacySinglePlaylist() {
        val multiJson = """
            {
              "deviceId": "dev_1",
              "deviceName": "Living Room TV",
              "deviceType": "ANDROID_TV",
              "isPaired": true,
              "playlists": [
                { "id": "vp_2", "name": "Movies", "token": "", "isActive": false, "isPrimary": false, "displayOrder": 2, "outputMode": "DIRECT", "backupVisibility": "STREAM_ONLY", "pinProtected": true, "playlistUrl": null, "epgUrl": null, "guideUrl": null },
                { "id": "vp_1", "name": "Sports", "token": "tok_1", "isActive": true, "isPrimary": true, "displayOrder": 0, "outputMode": "PROXY", "backupVisibility": "FULL", "pinProtected": false, "playlistUrl": "https://sf/get.php?token=tok_1", "epgUrl": "https://sf/xmltv.php?token=tok_1", "guideUrl": "https://sf/api/v1/tv/epg-guide?token=tok_1" }
              ]
            }
        """.trimIndent()
        val multi = StreamForgeJson.parseDeviceMe(buf(multiJson))!!
        assertEquals(2, multi.playlists.size)
        assertEquals(listOf("vp_1", "vp_2"), multi.playlists.map { it.id })
        assertTrue(multi.playlists[0].isActive)
        assertFalse(multi.playlists[1].isActive)
        assertTrue(multi.playlists[1].pinProtected)

        val legacyJson = """
            {
              "deviceId": "dev_legacy",
              "isPaired": true,
              "playlistId": "vp_legacy",
              "playlistToken": "tok_legacy",
              "playlistName": "Legacy List",
              "playlistActive": true,
              "outputMode": "PROXY",
              "backupVisibility": "FULL",
              "pinProtected": false
            }
        """.trimIndent()
        val legacy = StreamForgeJson.parseDeviceMe(buf(legacyJson))!!
        assertEquals(1, legacy.playlists.size)
        assertEquals("vp_legacy", legacy.playlists[0].id)
        assertEquals("tok_legacy", legacy.playlists[0].token)
        assertEquals("https://sf.example.com/get.php?token=tok_legacy", legacy.playlists[0].resolvedPlaylistUrl("https://sf.example.com"))
        assertEquals("https://sf.example.com/xmltv.php?token=tok_legacy", legacy.playlists[0].resolvedEpgUrl("https://sf.example.com"))
    }

    // ---- 6. Xtream StreamForge Extensions ----

    @Test
    fun xtreamExtensionsParseBackupVersionStreamsAndBase64Epg() {
        val authJson = """
            {
              "user_info": { "status": "Active", "max_connections": "1" },
              "server_info": {
                "url": "sf.example.com",
                "extensions": { "stream_backups": { "version": 1 } }
              }
            }
        """.trimIndent()
        val account = XtreamJson.account(buf(authJson))
        assertEquals(1, account.streamBackupsVersion)

        val backupsJson = """
            {
              "stream_id": "101",
              "backup_visibility": "FULL",
              "streams": [
                { "role": "primary", "priority": 0, "id": "101", "provider": "Alpha", "name": "ESPN Primary", "format": "HLS", "status": "ONLINE", "latency_ms": 60, "is_saturated": false, "url": "https://sf/live/u/p/101.m3u8" },
                { "role": "backup", "priority": 1, "id": "b_1", "provider": "Beta", "name": "ESPN Backup", "format": "MPEGTS", "status": "ONLINE", "latency_ms": 110, "is_saturated": false, "url": "https://sf/live/u/p/101.ts?backup=b_1" }
              ]
            }
        """.trimIndent()
        val backups = XtreamJson.streamBackups(buf(backupsJson))
        assertNotNull(backups)
        assertEquals("FULL", backups!!.backupVisibility)
        assertEquals("Alpha", backups.primary?.provider)
        assertEquals(1, backups.backups.size)
        assertEquals("b_1", backups.backups[0].id)

        // Base64("Sports Center") = U3BvcnRzIENlbnRlcg==, Base64("Live highlights") = TGl2ZSBoaWdobGlnaHRz
        val epgJson = """
            {
              "epg_listings": [
                { "id": "e1", "title": "U3BvcnRzIENlbnRlcg==", "description": "TGl2ZSBoaWdobGlnaHRz", "start_timestamp": "1798403400", "stop_timestamp": "1798407000", "has_archive": 1 }
              ]
            }
        """.trimIndent()
        val listings = XtreamJson.epgListings(buf(epgJson))
        assertEquals(1, listings.size)
        assertEquals("Sports Center", listings[0].title)
        assertEquals("Live highlights", listings[0].description)
        assertTrue(listings[0].hasArchive)
    }

    // ---- 7. Host Normalization, Validation & Origin Rewriting ----

    @Test
    fun hostNormalizationValidationAndOriginRewrite() {
        assertEquals("https://sf.example.com", StreamForgeUrls.normalizeBaseUrl("sf.example.com/"))
        assertEquals("https://sf.example.com:8443", StreamForgeUrls.normalizeBaseUrl("https://sf.example.com:8443/"))
        assertEquals("http://192.168.1.50:3000", StreamForgeUrls.normalizeBaseUrl("192.168.1.50:3000/"))
        assertEquals("http://localhost:3000", StreamForgeUrls.normalizeBaseUrl("localhost:3000"))
        assertEquals("https://192.168.1.50:3000", StreamForgeUrls.normalizeBaseUrl("https://192.168.1.50:3000/"))

        assertTrue(StreamForgeUrls.isValidBaseUrl("sf.example.com"))
        assertTrue(StreamForgeUrls.isValidBaseUrl("http://192.168.1.50:3000"))
        assertFalse(StreamForgeUrls.isValidBaseUrl(""))
        assertFalse(StreamForgeUrls.isValidBaseUrl("https://bad host"))

        assertEquals(
            "https://new.example.com/live/tok/ch_1.m3u8?backup=b1",
            StreamForgeUrls.replaceOrigin(
                "http://192.168.1.50:3000/live/tok/ch_1.m3u8?backup=b1",
                "http://192.168.1.50:3000",
                "https://new.example.com/",
            ),
        )
    }
}
