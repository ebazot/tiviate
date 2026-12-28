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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import app.tiviate.data.streamforge.StreamForgeConfig
import app.tiviate.data.streamforge.StreamForgeSyncManager
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.ToggleRow
import app.tiviate.ui.player.focusSoon
import app.tiviate.ui.t
import app.tiviate.ui.theme.Tokens
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

/**
 * Settings → StreamForge: pairing status, Sync Now, Unpair Device, auto-update intervals for
 * device sync / playlist refresh / EPG refresh, and live sync timestamps & counts.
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
        return
    }

    Column(Modifier.fillMaxWidth().testTag("settings_streamforge"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            t("Device Pairing"),
            style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold),
        )
        if (!cfg.isPaired) {
            Text(
                t("Not paired with a StreamForge server."),
                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize),
            )
            ActionButton(
                t("Pair with StreamForge"),
                onClick = { nav.push(Screen.StreamForgePairing) },
                primary = true,
                tag = "sf_settings_pair",
                icon = Icons.Rounded.Link,
            )
        } else {
            Column(
                Modifier.fillMaxWidth().background(Tokens.Surface, Tokens.Shape).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    t("Paired"),
                    style = TextStyle(color = Tokens.Live, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold),
                )
                Text("${t("Server")}: ${cfg.serverUrl}", style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize))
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
                    t("Unpair Device"),
                    onClick = { confirmUnpair = true },
                    tag = "sf_unpair_device",
                )
            }
        }

        Text(
            t("Auto-Updates"),
            modifier = Modifier.padding(top = 8.dp),
            style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Bold),
        )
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
        StreamForgeIntervalRow(
            label = t("Device sync interval"),
            value = formatIntervalMinutes(cfg.deviceSyncIntervalMin),
            tag = "sf_device_interval",
            onClick = {
                val next = nextOption(StreamForgeConfig.DEVICE_SYNC_OPTIONS_MIN, cfg.deviceSyncIntervalMin)
                scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(deviceSyncIntervalMin = next) }
            },
        )
        StreamForgeIntervalRow(
            label = t("Playlist refresh interval"),
            value = formatIntervalMinutes(cfg.playlistRefreshIntervalMin),
            tag = "sf_playlist_interval",
            onClick = {
                val next = nextOption(StreamForgeConfig.PLAYLIST_REFRESH_OPTIONS_MIN, cfg.playlistRefreshIntervalMin)
                scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(playlistRefreshIntervalMin = next) }
            },
        )
        StreamForgeIntervalRow(
            label = t("EPG refresh interval"),
            value = formatIntervalMinutes(cfg.epgRefreshIntervalMin),
            tag = "sf_epg_interval",
            onClick = {
                val next = nextOption(StreamForgeConfig.EPG_REFRESH_OPTIONS_MIN, cfg.epgRefreshIntervalMin)
                scope.launch { graph.streamForgeStore.updateAutoUpdatePrefs(epgRefreshIntervalMin = next) }
            },
        )
    }
}

@Composable
private fun StreamForgeIntervalRow(label: String, value: String, tag: String, onClick: () -> Unit) {
    app.tiviate.ui.components.FocusSurface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag(tag),
        container = Tokens.Surface,
        scale = 1.02f,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize))
            Text(value, style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold))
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
