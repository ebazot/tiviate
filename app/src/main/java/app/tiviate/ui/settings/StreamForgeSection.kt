package app.tiviate.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import app.tiviate.core.streamforge.StreamForgeUrls
import app.tiviate.data.streamforge.StreamForgeConfig
import app.tiviate.data.streamforge.StreamForgeSyncManager
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.ToggleRow
import app.tiviate.ui.components.TvTextField
import app.tiviate.ui.player.focusSoon
import app.tiviate.ui.t
import app.tiviate.ui.theme.Tokens
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

/**
 * Settings → StreamForge: configure StreamForge host URL (before or after pairing), pairing status,
 * Sync Now, Unpair Device, auto-update intervals for device sync / playlist refresh / EPG refresh,
 * and live sync timestamps & counts.
 */
@Composable
internal fun StreamForgeSettingsSection() {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val cfg by graph.streamForgeStore.config.collectAsStateWithLifecycle(StreamForgeConfig())
    val syncing by graph.streamForgeSync.syncing.collectAsStateWithLifecycle()
    val allPlaylists by graph.playlists.playlists.collectAsStateWithLifecycle(emptyList())
    val sfPlaylists = remember(allPlaylists) { allPlaylists.filter { it.streamForgeId != null } }

    var hostInput by remember(cfg.serverUrl) { mutableStateOf(cfg.serverUrl) }
    var savingHost by remember { mutableStateOf(false) }
    var hostStatus by remember { mutableStateOf<Pair<String, Boolean>?>(null) } // message to isError
    var confirmUnpair by remember { mutableStateOf(false) }
    var syncNote by remember { mutableStateOf<String?>(null) }
    var statsTick by remember { mutableIntStateOf(0) }

    val stats by produceState(Triple(0, 0, 0L to 0L), sfPlaylists, statsTick) {
        val channelCount = sfPlaylists.sumOf { graph.db.channels().count(it.id) }
        val progCount = graph.db.epg().countAllProgrammes()
        val lastPl = sfPlaylists.mapNotNull { it.lastSyncAt }.maxOrNull() ?: 0L
        val lastEpg = sfPlaylists.mapNotNull { graph.db.epg().autoSource(it.id)?.lastSyncAt }.maxOrNull() ?: 0L
        value = Triple(channelCount, progCount, lastPl to lastEpg)
    }

    if (confirmUnpair) {
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { focusSoon(first) }
        SectionColumn {
            Column(
                Modifier.fillMaxWidth().background(Tokens.Surface, Tokens.Shape).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    t("Unpair this device from StreamForge?"),
                    style = TextStyle(color = Tokens.Text, fontSize = Tokens.HeadingSize, fontWeight = FontWeight.SemiBold),
                )
                Text(
                    t("The stored Device JWT will be cleared. You can pair again anytime with a new 6-digit code."),
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionButton(
                        t("Unpair"),
                        onClick = {
                            confirmUnpair = false
                            scope.launch {
                                graph.streamForgeSync.unpair()
                                nav.replaceAll(Screen.StreamForgePairing)
                            }
                        },
                        modifier = Modifier.focusRequester(first),
                        primary = true,
                        tag = "sf_confirm_unpair",
                    )
                    ActionButton(t("Cancel"), onClick = { confirmUnpair = false }, tag = "sf_cancel_unpair")
                }
            }
        }
        return
    }

    SectionColumn {
        Heading(t("StreamForge Host"))
        Caption(t("Enter your StreamForge server address (for example https://streamforge.example.com or http://192.168.1.50:3000)."))
        TvTextField(
            label = t("Host URL"),
            value = hostInput,
            onValueChange = {
                hostInput = it
                hostStatus = null
            },
            modifier = Modifier.fillMaxWidth(),
            tag = "sf_settings_host",
            hint = "https://streamforge.example.com",
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Done,
            clearable = true,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(
                if (savingHost) t("Saving…") else t("Save Host"),
                onClick = {
                    if (savingHost) return@ActionButton
                    savingHost = true
                    hostStatus = null
                    scope.launch {
                        when (val out = graph.streamForgeSync.updateServerHost(hostInput)) {
                            is StreamForgeSyncManager.HostUpdateOutcome.SavedUnpaired -> {
                                hostInput = out.serverUrl
                                hostStatus = "${t("Host saved")}: ${out.serverUrl}" to false
                            }
                            is StreamForgeSyncManager.HostUpdateOutcome.UpdatedAndSynced -> {
                                hostInput = out.serverUrl
                                statsTick++
                                hostStatus = "${t("Host updated & synced")}: ${out.serverUrl}" to false
                            }
                            is StreamForgeSyncManager.HostUpdateOutcome.UpdatedSyncFailed -> {
                                hostInput = out.serverUrl
                                hostStatus = "${t("Host saved, sync failed")}: ${out.message}" to true
                            }
                            is StreamForgeSyncManager.HostUpdateOutcome.InvalidHost -> {
                                hostStatus = out.message to true
                            }
                            StreamForgeSyncManager.HostUpdateOutcome.Unpaired -> {
                                nav.replaceAll(Screen.StreamForgePairing)
                            }
                        }
                        savingHost = false
                    }
                },
                primary = !cfg.isPaired || StreamForgeUrls.normalizeBaseUrl(hostInput) != cfg.serverUrl,
                tag = "sf_save_host",
                icon = Icons.Rounded.Save,
            )
            if (!cfg.isPaired) {
                ActionButton(
                    t("Pair with StreamForge"),
                    onClick = {
                        scope.launch {
                            if (hostInput.isNotBlank() && StreamForgeUrls.isValidBaseUrl(hostInput)) {
                                graph.streamForgeStore.saveServerUrl(hostInput)
                            }
                            nav.push(Screen.StreamForgePairing)
                        }
                    },
                    primary = true,
                    tag = "sf_settings_pair",
                    icon = Icons.Rounded.Link,
                )
            }
        }
        hostStatus?.let { (msg, isError) ->
            Text(
                msg,
                modifier = Modifier.padding(horizontal = 4.dp).testTag("sf_host_status"),
                style = TextStyle(color = if (isError) Tokens.Danger else Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Medium),
            )
        }

        Heading(t("Device Pairing"))
        if (!cfg.isPaired) {
            Caption(t("Not paired with a StreamForge server yet. Set your host above, then pair using a 6-digit code."))
        } else {
            Column(
                Modifier.fillMaxWidth().background(Tokens.Surface, Tokens.Shape).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    t("Paired"),
                    style = TextStyle(color = Tokens.Live, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold),
                )
                Text("${t("Host")}: ${cfg.serverUrl}", style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize))
                Text("${t("Device")}: ${cfg.deviceName} (${cfg.deviceType})", style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize))
                val activeCount = sfPlaylists.count { it.enabled && !it.streamForgeToken.isNullOrBlank() }
                Text(
                    "${t("Assigned playlists")}: $activeCount active / ${sfPlaylists.size} total · ${stats.first} channels · ${stats.second} EPG programmes",
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                )
                Text(
                    "${t("Last device sync")}: ${formatStamp(cfg.lastDeviceSyncAt)}",
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                )
                Text(
                    "${t("Last playlist sync")}: ${formatStamp(stats.third.first)} · ${t("Last EPG sync")}: ${formatStamp(stats.third.second)}",
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                )
                cfg.lastDeviceSyncError?.let {
                    Text("${t("Last error")}: $it", style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize))
                }
                syncNote?.let {
                    Text(it, style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(
                    if (syncing) t("Syncing…") else t("Sync Now"),
                    onClick = {
                        if (!syncing) scope.launch {
                            syncNote = null
                            when (val res = graph.streamForgeSync.syncDevice(force = true, refreshAllContent = true, reason = "settings_manual")) {
                                is StreamForgeSyncManager.DeviceSyncOutcome.Synced -> {
                                    statsTick++
                                    syncNote = t("Sync complete")
                                }
                                is StreamForgeSyncManager.DeviceSyncOutcome.TransientFailure -> syncNote = res.message
                                StreamForgeSyncManager.DeviceSyncOutcome.Unpaired -> nav.replaceAll(Screen.StreamForgePairing)
                                StreamForgeSyncManager.DeviceSyncOutcome.Skipped -> Unit
                            }
                        }
                    },
                    primary = true,
                    tag = "sf_sync_now",
                    icon = Icons.Rounded.Refresh,
                )
                ActionButton(
                    t("Re-Pair"),
                    onClick = { nav.push(Screen.StreamForgePairing) },
                    tag = "sf_repair_device",
                    icon = Icons.Rounded.Link,
                )
                ActionButton(
                    t("Unpair Device"),
                    onClick = { confirmUnpair = true },
                    tag = "sf_unpair_device",
                )
            }
        }

        Heading(t("Auto-Updates"))
        ToggleRow(
            t("Zero-touch auto-updates"),
            cfg.autoUpdateEnabled,
            onToggle = {
                scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(autoUpdateEnabled = !cfg.autoUpdateEnabled) }
            },
            tag = "sf_auto_update_toggle",
            caption = t("Automatically check for device changes, rotated tokens, and conditional ETag playlist & EPG updates without interrupting playback."),
        )
        ToggleRow(
            t("Refresh playlists on launch"),
            cfg.playlistSyncOnLaunch,
            onToggle = {
                scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(playlistSyncOnLaunch = !cfg.playlistSyncOnLaunch) }
            },
            tag = "sf_playlist_on_launch",
        )
        ValueRow(
            label = t("Device sync interval"),
            value = formatIntervalMinutes(cfg.deviceSyncIntervalMin),
            tag = "sf_device_interval",
        ) {
            val next = nextOption(StreamForgeConfig.DEVICE_SYNC_OPTIONS_MIN, cfg.deviceSyncIntervalMin)
            scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(deviceSyncIntervalMin = next) }
        }
        ValueRow(
            label = t("Playlist refresh interval"),
            value = formatIntervalMinutes(cfg.playlistRefreshIntervalMin),
            tag = "sf_playlist_interval",
        ) {
            val next = nextOption(StreamForgeConfig.PLAYLIST_REFRESH_OPTIONS_MIN, cfg.playlistRefreshIntervalMin)
            scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(playlistRefreshIntervalMin = next) }
        }
        ValueRow(
            label = t("EPG refresh interval"),
            value = formatIntervalMinutes(cfg.epgRefreshIntervalMin),
            tag = "sf_epg_interval",
        ) {
            val next = nextOption(StreamForgeConfig.EPG_REFRESH_OPTIONS_MIN, cfg.epgRefreshIntervalMin)
            scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(epgRefreshIntervalMin = next) }
        }
    }
}

private fun nextOption(options: List<Int>, current: Int): Int {
    val i = options.indexOf(current)
    return options[(i + 1) % options.size]
}

private fun formatIntervalMinutes(min: Int): String = when {
    min <= 0 -> t("Manual")
    min < 60 -> "${min}m"
    min % 60 == 0 -> "${min / 60}h"
    else -> "${min}m"
}

private fun formatStamp(ms: Long): String {
    if (ms <= 0L) return t("Never")
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))
}
