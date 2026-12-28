package app.tiviate.ui.streamforge

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import app.tiviate.data.streamforge.StreamForgeClient
import app.tiviate.data.streamforge.StreamForgeConfig
import app.tiviate.data.streamforge.StreamForgePairingManager
import app.tiviate.data.streamforge.StreamForgeSyncManager
import app.tiviate.ui.LocalGraph
import app.tiviate.ui.LocalNavigator
import app.tiviate.ui.Screen
import app.tiviate.ui.components.ActionButton
import app.tiviate.ui.components.QrImage
import app.tiviate.ui.components.Spinner
import app.tiviate.ui.components.TvTextField
import app.tiviate.ui.player.focusSoon
import app.tiviate.ui.t
import app.tiviate.ui.theme.Tokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 6-digit StreamForge Device Pairing screen:
 * - User enters (or confirms) their StreamForge server URL
 * - Displays the 6-digit PIN (`849-201`), live countdown to `expiresAt`, QR code, and WS/polling transport status
 * - Automatically refreshes expired PINs and navigates cleanly once paired
 */
@Composable
fun StreamForgePairingScreen() {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val pairing = graph.streamForgePairing
    val state by pairing.state.collectAsStateWithLifecycle()
    val cfg by graph.streamForgeStore.config.collectAsStateWithLifecycle(StreamForgeConfig())

    var serverInput by remember { mutableStateOf("") }
    var initialized by remember { mutableStateOf(false) }
    LaunchedEffect(cfg.serverUrl) {
        if (!initialized && cfg.serverUrl.isNotBlank()) {
            serverInput = cfg.serverUrl
            initialized = true
        }
    }

    DisposableEffect(Unit) {
        onDispose { pairing.cancel() }
    }

    // Navigate automatically once pairing confirmation is received and playlists are reconciled.
    LaunchedEffect(state) {
        val paired = state as? StreamForgePairingManager.State.Paired ?: return@LaunchedEffect
        val roomId = paired.defaultPlaylistRoomId
        pairing.reset()
        if (roomId != null) {
            nav.replaceAll(Screen.Syncing(roomId))
        } else {
            nav.replaceAll(Screen.NoActivePlaylists)
        }
    }

    val urlFocus = remember { FocusRequester() }
    val newCodeFocus = remember { FocusRequester() }

    Box(
        Modifier
            .fillMaxSize()
            .background(Tokens.Background)
            .padding(horizontal = 40.dp, vertical = 28.dp)
            .testTag("streamforge_pairing_screen"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 780.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .background(Tokens.Surface, RoundedCornerShape(22.dp))
                .border(1.dp, Tokens.Outline, RoundedCornerShape(22.dp))
                .padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Rounded.Sync, contentDescription = null, tint = Tokens.Cyan, modifier = Modifier.size(30.dp))
                Column {
                    Text(
                        t("Pair with StreamForge"),
                        style = TextStyle(color = Tokens.Text, fontSize = Tokens.TitleSize, fontWeight = FontWeight.Bold),
                    )
                    Text(
                        t("Connect this device using a 6-digit pairing code — no manual URLs or tokens required."),
                        style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                    )
                }
            }

            when (val s = state) {
                is StreamForgePairingManager.State.Idle,
                is StreamForgePairingManager.State.Error,
                -> {
                    LaunchedEffect(Unit) { focusSoon(urlFocus) }
                    TvTextField(
                        label = t("StreamForge host"),
                        value = serverInput,
                        onValueChange = { serverInput = it },
                        modifier = Modifier.fillMaxWidth().focusRequester(urlFocus),
                        tag = "sf_server_url",
                        hint = "https://streamforge.example.com",
                        keyboardType = KeyboardType.Uri,
                        imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                        clearable = true,
                    )
                    Text(
                        t("Examples: https://streamforge.example.com or http://192.168.1.50:3000"),
                        style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                    )
                    if (s is StreamForgePairingManager.State.Error) {
                        Text(
                            s.message,
                            modifier = Modifier.testTag("sf_pairing_error"),
                            style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize, fontWeight = FontWeight.Medium),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ActionButton(
                            t("Get Pairing Code"),
                            onClick = { pairing.start(scope, serverInput) },
                            primary = true,
                            tag = "sf_request_pin",
                            icon = Icons.Rounded.Link,
                        )
                        ActionButton(
                            t("Back"),
                            onClick = { if (!nav.back()) nav.replaceAll(Screen.Welcome) },
                            tag = "sf_pairing_back",
                        )
                    }
                }

                is StreamForgePairingManager.State.Requesting -> {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Spinner(28.dp)
                        Text(
                            t("Requesting pairing code…"),
                            style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize),
                        )
                    }
                }

                is StreamForgePairingManager.State.Waiting -> {
                    LaunchedEffect(s.pin) { focusSoon(newCodeFocus) }
                    var nowMs by remember(s.pin) { mutableLongStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(s.pin, s.expiresAtMs) {
                        while (true) {
                            nowMs = System.currentTimeMillis()
                            delay(1_000)
                        }
                    }
                    val remainingSec = ((s.expiresAtMs - nowMs) / 1000L).coerceAtLeast(0L)
                    val countdown = String.format(java.util.Locale.ROOT, "%d:%02d", remainingSec / 60L, remainingSec % 60L)

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(28.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                t("Enter this code in your StreamForge dashboard:"),
                                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize),
                            )
                            Text(
                                s.displayPin,
                                modifier = Modifier
                                    .background(Tokens.Raised, RoundedCornerShape(14.dp))
                                    .padding(horizontal = 24.dp, vertical = 14.dp)
                                    .testTag("sf_pairing_pin"),
                                style = TextStyle(
                                    color = Tokens.Cyan,
                                    fontSize = 44.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    letterSpacing = 4.sp,
                                ),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${t("Expires in")} $countdown",
                                    modifier = Modifier.testTag("sf_pairing_countdown"),
                                    style = TextStyle(color = Tokens.Text, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold),
                                )
                                Text(
                                    if (s.transport == StreamForgePairingManager.Transport.WEBSOCKET) {
                                        t("Live connection active")
                                    } else {
                                        t("Checking for confirmation…")
                                    },
                                    modifier = Modifier.testTag("sf_pairing_transport"),
                                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                                )
                            }
                            Text(
                                "${t("Server")}: ${s.serverUrl}",
                                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                            )
                        }
                        Box(
                            Modifier
                                .background(Tokens.Raised, RoundedCornerShape(16.dp))
                                .padding(12.dp)
                                .testTag("sf_pairing_qr"),
                        ) {
                            QrImage(s.pin, 152.dp)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ActionButton(
                            t("New Code"),
                            onClick = { pairing.start(scope, s.serverUrl) },
                            modifier = Modifier.focusRequester(newCodeFocus),
                            primary = true,
                            tag = "sf_new_code",
                            icon = Icons.Rounded.Refresh,
                        )
                        ActionButton(
                            t("Change Server"),
                            onClick = { pairing.reset() },
                            tag = "sf_change_server",
                        )
                        ActionButton(
                            t("Cancel"),
                            onClick = {
                                pairing.reset()
                                if (!nav.back()) nav.replaceAll(Screen.Welcome)
                            },
                            tag = "sf_cancel_pairing",
                        )
                    }
                }

                is StreamForgePairingManager.State.Paired -> {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Spinner(28.dp)
                        Text(
                            t("Device paired! Loading playlists…"),
                            style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.BodySize, fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Shown when paired with StreamForge and `playlists: []` (or all playlists have `isActive: false`).
 * Keeps the device paired and offers a manual Refresh button (`GET /api/v1/devices/me`).
 */
@Composable
fun NoActivePlaylistsScreen() {
    val graph = LocalGraph.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val cfg by graph.streamForgeStore.config.collectAsStateWithLifecycle(StreamForgeConfig())
    val syncing by graph.streamForgeSync.syncing.collectAsStateWithLifecycle()
    var message by remember { mutableStateOf<String?>(null) }
    val refreshFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) { focusSoon(refreshFocus) }

    Box(
        Modifier
            .fillMaxSize()
            .background(Tokens.Background)
            .padding(32.dp)
            .testTag("sf_no_active_playlists"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .background(Tokens.Surface, RoundedCornerShape(22.dp))
                .border(1.dp, Tokens.Outline, RoundedCornerShape(22.dp))
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(Icons.Rounded.Sync, contentDescription = null, tint = Tokens.Cyan, modifier = Modifier.size(40.dp))
            Text(
                t("No active playlists assigned"),
                textAlign = TextAlign.Center,
                style = TextStyle(color = Tokens.Text, fontSize = Tokens.TitleSize, fontWeight = FontWeight.Bold),
            )
            Text(
                t("This device is paired with StreamForge, but no active playlists are currently assigned to it. Assign or activate a playlist in StreamForge, then select Refresh."),
                textAlign = TextAlign.Center,
                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.BodySize),
            )
            if (cfg.serverUrl.isNotBlank()) {
                Text(
                    "${cfg.deviceName} · ${cfg.serverUrl}",
                    style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
                )
            }
            message?.let {
                Text(it, style = TextStyle(color = Tokens.Cyan, fontSize = Tokens.CaptionSize))
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(
                    if (syncing) t("Refreshing…") else t("Refresh"),
                    onClick = {
                        if (!syncing) scope.launch {
                            message = null
                            when (val res = graph.streamForgeSync.syncDevice(force = true, refreshAllContent = true, reason = "no_playlists_refresh")) {
                                is StreamForgeSyncManager.DeviceSyncOutcome.Synced -> {
                                    val target = res.defaultPlaylistId
                                    if (target != null) {
                                        nav.replaceAll(Screen.Syncing(target))
                                    } else {
                                        message = t("Still no active playlists assigned.")
                                    }
                                }
                                is StreamForgeSyncManager.DeviceSyncOutcome.TransientFailure -> message = res.message
                                StreamForgeSyncManager.DeviceSyncOutcome.Unpaired -> nav.replaceAll(Screen.StreamForgePairing)
                                StreamForgeSyncManager.DeviceSyncOutcome.Skipped -> Unit
                            }
                        }
                    },
                    modifier = Modifier.focusRequester(refreshFocus),
                    primary = true,
                    tag = "sf_refresh_playlists",
                    icon = Icons.Rounded.Refresh,
                )
                ActionButton(
                    t("Settings"),
                    onClick = {
                        app.tiviate.ui.settings.settingsOpenSection("StreamForge")
                        nav.push(Screen.Settings)
                    },
                    tag = "sf_no_playlists_settings",
                    icon = Icons.Rounded.Settings,
                )
            }
        }
    }
}

/**
 * Parental PIN prompt for StreamForge `pinProtected` playlists.
 * Verifies against `POST /api/v1/tv/verify-pin` and unlocks access for the current session on 200 OK.
 */
@Composable
fun StreamForgePinDialog(
    challenge: StreamForgeSyncManager.PinChallenge,
    onDismiss: () -> Unit,
) {
    val graph = LocalGraph.current
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }

    BackHandler(onBack = onDismiss)
    LaunchedEffect(Unit) { focusSoon(fieldFocus) }

    fun submit() {
        val code = pin.trim()
        if (code.isEmpty() || checking) return
        checking = true
        error = null
        scope.launch {
            when (val res = graph.streamForgeSync.verifyPlaylistPin(challenge.playlist, code)) {
                StreamForgeClient.PinVerifyResult.Valid -> {
                    checking = false
                    onDismiss()
                    challenge.onUnlocked()
                }
                is StreamForgeClient.PinVerifyResult.Invalid -> {
                    checking = false
                    pin = ""
                    error = res.error
                }
                is StreamForgeClient.PinVerifyResult.Unauthorized -> {
                    checking = false
                    error = t("Session expired — please sync StreamForge.")
                }
                is StreamForgeClient.PinVerifyResult.Error -> {
                    checking = false
                    error = res.message
                }
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Tokens.Scrim)
            .testTag("sf_pin_dialog"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .background(Tokens.Surface, Tokens.Shape)
                .border(1.dp, Tokens.Outline, Tokens.Shape)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = Tokens.Cyan, modifier = Modifier.size(24.dp))
                Text(
                    challenge.playlist.name,
                    style = TextStyle(color = Tokens.Text, fontSize = Tokens.HeadingSize, fontWeight = FontWeight.Bold),
                )
            }
            Text(
                t("This playlist is protected by a StreamForge parental PIN."),
                style = TextStyle(color = Tokens.TextSecondary, fontSize = Tokens.CaptionSize),
            )
            TvTextField(
                value = pin,
                onValueChange = { pin = it; error = null },
                label = t("Enter parental PIN"),
                modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus).testTag("sf_pin_input"),
                password = true,
                keyboardType = KeyboardType.NumberPassword,
            )
            error?.let {
                Text(it, modifier = Modifier.testTag("sf_pin_error"), style = TextStyle(color = Tokens.Danger, fontSize = Tokens.CaptionSize))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(
                    if (checking) t("Checking…") else t("Unlock"),
                    onClick = ::submit,
                    primary = true,
                    tag = "sf_pin_submit",
                )
                ActionButton(t("Cancel"), onClick = onDismiss, tag = "sf_pin_cancel")
            }
        }
    }
}
