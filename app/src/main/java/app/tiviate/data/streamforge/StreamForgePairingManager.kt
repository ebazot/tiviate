package app.tiviate.data.streamforge

import app.tiviate.core.streamforge.PairingConfirmation
import app.tiviate.core.streamforge.StreamForgeUrls
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.WebSocket

/**
 * Manages the 6-digit StreamForge Device Pairing flow:
 * 1. Requests a pairing PIN with a durable `hardwareFingerprint`.
 * 2. Subscribes via WebSocket (`/api/v1/devices/pair/subscribe`) as primary channel.
 * 3. Falls back automatically to HTTP polling (`/api/v1/devices/pair/status` every 4.5 s) if WS fails/disconnects.
 * 4. Automatically refreshes the PIN on countdown expiry (`expiresAt`), WS close `4001`, or HTTP `404`.
 */
class StreamForgePairingManager(
    private val client: StreamForgeClient,
    private val store: StreamForgeStore,
    private val onConfirmed: suspend (serverUrl: String, confirmation: PairingConfirmation) -> Long?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) {
    enum class Transport { WEBSOCKET, POLLING }

    sealed interface State {
        data object Idle : State
        data class Requesting(val serverUrl: String) : State
        data class Waiting(
            val serverUrl: String,
            val pin: String,
            val displayPin: String,
            val expiresAtMs: Long,
            val transport: Transport,
            val statusNote: String? = null,
        ) : State
        data class Paired(
            val serverUrl: String,
            val confirmation: PairingConfirmation,
            val defaultPlaylistRoomId: Long?,
        ) : State
        data class Error(val serverUrl: String, val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private var activeJob: Job? = null
    private var activeSocket: WebSocket? = null
    private var pollJob: Job? = null
    private var expiryJob: Job? = null
    private val confirmedGuard = AtomicBoolean(false)

    /** Begins (or restarts) pairing against [rawServerUrl]. */
    fun start(scope: CoroutineScope, rawServerUrl: String) {
        if (!StreamForgeUrls.isValidBaseUrl(rawServerUrl)) {
            _state.value = State.Error("", "Enter a valid StreamForge host (e.g. https://streamforge.example.com)")
            return
        }
        val serverUrl = StreamForgeUrls.normalizeBaseUrl(rawServerUrl)
        cancel()
        confirmedGuard.set(false)
        activeJob = scope.launch {
            store.saveServerUrl(serverUrl)
            requestAndSubscribe(scope, serverUrl)
        }
    }

    /** Cancels all active WebSocket, polling, and expiry timers cleanly. */
    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        closeActiveSession()
    }

    fun reset() {
        cancel()
        _state.value = State.Idle
    }

    private fun closeActiveSession() {
        pollJob?.cancel()
        pollJob = null
        expiryJob?.cancel()
        expiryJob = null
        activeSocket?.let { runCatching { it.close(1000, "cancelled") } }
        activeSocket = null
    }

    private suspend fun requestAndSubscribe(scope: CoroutineScope, serverUrl: String) {
        closeActiveSession()
        if (confirmedGuard.get()) return
        _state.value = State.Requesting(serverUrl)

        val cfg = store.current()
        val fingerprint = store.getOrCreateFingerprint()
        val challenge = try {
            withContext(Dispatchers.IO) {
                client.requestPairing(serverUrl, fingerprint, cfg.deviceName, cfg.deviceType)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = State.Error(serverUrl, e.message ?: "Could not reach StreamForge server")
            return
        }

        if (confirmedGuard.get()) return
        val displayPin = StreamForgeUrls.formatPinDisplay(challenge.pairingPin)
        _state.value = State.Waiting(
            serverUrl = serverUrl,
            pin = challenge.pairingPin,
            displayPin = displayPin,
            expiresAtMs = challenge.expiresAtMs,
            transport = Transport.WEBSOCKET,
            statusNote = null,
        )

        // Start expiry watcher: automatically request a fresh PIN when TTL expires.
        expiryJob = scope.launch {
            val waitMs = (challenge.expiresAtMs - clock()).coerceAtLeast(1_000L)
            delay(waitMs)
            if (!confirmedGuard.get() && isActive) {
                launchRefresh(scope, serverUrl)
            }
        }

        // Open WebSocket primary channel.
        activeSocket = client.openPairingWebSocket(
            baseUrl = serverUrl,
            pin = challenge.pairingPin,
            secret = challenge.pairingSecret,
            onOpen = {
                val cur = _state.value
                if (cur is State.Waiting && cur.pin == challenge.pairingPin) {
                    _state.value = cur.copy(transport = Transport.WEBSOCKET, statusNote = null)
                }
            },
            onPaired = { conf ->
                handleConfirmed(scope, serverUrl, conf)
            },
            onExpired = {
                if (!confirmedGuard.get()) {
                    launchRefresh(scope, serverUrl)
                }
            },
            onDisconnected = { reason ->
                if (!confirmedGuard.get()) {
                    startPollingFallback(scope, serverUrl, challenge.pairingPin, challenge.pairingSecret, challenge.expiresAtMs, reason)
                }
            },
        )
    }

    private fun launchRefresh(scope: CoroutineScope, serverUrl: String) {
        if (confirmedGuard.get()) return
        activeJob = scope.launch { requestAndSubscribe(scope, serverUrl) }
    }

    private fun startPollingFallback(
        scope: CoroutineScope,
        serverUrl: String,
        pin: String,
        secret: String,
        expiresAtMs: Long,
        reason: String?,
    ) {
        if (confirmedGuard.get()) return
        if (pollJob?.isActive == true) return
        val cur = _state.value
        if (cur is State.Waiting && cur.pin == pin) {
            _state.value = cur.copy(transport = Transport.POLLING, statusNote = reason)
        }
        pollJob = scope.launch {
            while (isActive && !confirmedGuard.get()) {
                if (clock() >= expiresAtMs) {
                    launchRefresh(scope, serverUrl)
                    return@launch
                }
                when (val result = withContext(Dispatchers.IO) { client.pollPairingStatus(serverUrl, pin, secret) }) {
                    is StreamForgeClient.PairPollResult.Paired -> {
                        handleConfirmed(scope, serverUrl, result.confirmation)
                        return@launch
                    }
                    StreamForgeClient.PairPollResult.Expired -> {
                        launchRefresh(scope, serverUrl)
                        return@launch
                    }
                    StreamForgeClient.PairPollResult.Pending -> Unit
                    is StreamForgeClient.PairPollResult.Error -> Unit
                }
                delay(pollIntervalMs)
            }
        }
    }

    private fun handleConfirmed(scope: CoroutineScope, serverUrl: String, conf: PairingConfirmation) {
        if (!confirmedGuard.compareAndSet(false, true)) return
        closeActiveSession()
        scope.launch {
            val cfg = store.current()
            store.savePairing(
                serverUrl = serverUrl,
                deviceId = conf.deviceId,
                deviceJwt = conf.deviceJwt,
                deviceName = cfg.deviceName,
                deviceType = cfg.deviceType,
                pairedAtMs = clock(),
            )
            val defaultRoomId = runCatching { onConfirmed(serverUrl, conf) }.getOrNull()
            _state.value = State.Paired(serverUrl, conf, defaultRoomId)
        }
    }

    companion object {
        /** Respects StreamForge's 30 req/min/IP rate limit (~13 req/min). */
        const val DEFAULT_POLL_INTERVAL_MS = 4_500L
    }
}
