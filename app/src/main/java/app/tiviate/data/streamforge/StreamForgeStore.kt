package app.tiviate.data.streamforge

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Persistent StreamForge device configuration and auto-update preferences.
 *
 * - `hardwareFingerprint` is generated once per installation and NEVER regenerated on unpair/re-pair
 *   so StreamForge updates the existing device record instead of creating duplicates.
 * - `deviceJwt` is encrypted at rest using Android Keystore AES-256-GCM when available (with a clean
 *   fallback for non-Keystore JVM/Robolectric unit tests).
 */
data class StreamForgeConfig(
    val hardwareFingerprint: String = "",
    val serverUrl: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val deviceType: String = "ANDROID_TV",
    val deviceJwt: String = "",
    val pairedAtMs: Long = 0L,
    val lastDeviceSyncAt: Long = 0L,
    val lastDeviceSyncError: String? = null,
    val noActivePlaylists: Boolean = false,
    val autoUpdateEnabled: Boolean = true,
    val deviceSyncIntervalMin: Int = DEFAULT_DEVICE_SYNC_MIN,
    val playlistSyncOnLaunch: Boolean = true,
    val playlistRefreshIntervalMin: Int = DEFAULT_PLAYLIST_REFRESH_MIN,
    val epgRefreshIntervalMin: Int = DEFAULT_EPG_REFRESH_MIN,
) {
    val isPaired: Boolean get() = serverUrl.isNotBlank() && deviceId.isNotBlank() && deviceJwt.isNotBlank()

    companion object {
        const val DEFAULT_DEVICE_SYNC_MIN = 15
        const val DEFAULT_PLAYLIST_REFRESH_MIN = 30
        const val DEFAULT_EPG_REFRESH_MIN = 240
        val DEVICE_SYNC_OPTIONS_MIN = listOf(5, 15, 30, 60)
        val PLAYLIST_REFRESH_OPTIONS_MIN = listOf(30, 60, 360, 0) // 0 = Manual
        val EPG_REFRESH_OPTIONS_MIN = listOf(120, 240, 720, 0) // 0 = Manual
    }
}

class StreamForgeStore(
    private val store: DataStore<Preferences>,
    private val crypto: SecretBox = KeystoreSecretBox(),
    private val defaultDeviceName: () -> String = { defaultName() },
    private val defaultDeviceType: () -> String = { "ANDROID_TV" },
) {
    /** Session-only set of unlocked StreamForge `playlist.id` values (cleared on app stop/unpair). */
    private val _unlockedPlaylists = MutableStateFlow<Set<String>>(emptySet())
    val unlockedPlaylists: StateFlow<Set<String>> = _unlockedPlaylists

    fun isPlaylistUnlocked(streamForgePlaylistId: String): Boolean = streamForgePlaylistId in _unlockedPlaylists.value

    fun markPlaylistUnlocked(streamForgePlaylistId: String) {
        _unlockedPlaylists.update { it + streamForgePlaylistId }
    }

    fun clearSessionUnlocks() {
        _unlockedPlaylists.value = emptySet()
    }

    val config: Flow<StreamForgeConfig> = store.data.map { p ->
        val encJwt = p[DEVICE_JWT_ENC]
        val jwt = encJwt?.let { crypto.decrypt(it) }.orEmpty()
        StreamForgeConfig(
            hardwareFingerprint = p[FINGERPRINT].orEmpty(),
            serverUrl = p[SERVER_URL].orEmpty(),
            deviceId = p[DEVICE_ID].orEmpty(),
            deviceName = p[DEVICE_NAME] ?: defaultDeviceName(),
            deviceType = p[DEVICE_TYPE] ?: defaultDeviceType(),
            deviceJwt = jwt,
            pairedAtMs = p[PAIRED_AT] ?: 0L,
            lastDeviceSyncAt = p[LAST_DEVICE_SYNC] ?: 0L,
            lastDeviceSyncError = p[LAST_DEVICE_ERROR],
            noActivePlaylists = p[NO_ACTIVE_PLAYLISTS] ?: false,
            autoUpdateEnabled = p[AUTO_UPDATE_ENABLED] ?: true,
            deviceSyncIntervalMin = p[DEVICE_SYNC_MIN] ?: StreamForgeConfig.DEFAULT_DEVICE_SYNC_MIN,
            playlistSyncOnLaunch = p[PLAYLIST_SYNC_LAUNCH] ?: true,
            playlistRefreshIntervalMin = p[PLAYLIST_REFRESH_MIN] ?: StreamForgeConfig.DEFAULT_PLAYLIST_REFRESH_MIN,
            epgRefreshIntervalMin = p[EPG_REFRESH_MIN] ?: StreamForgeConfig.DEFAULT_EPG_REFRESH_MIN,
        )
    }

    suspend fun current(): StreamForgeConfig = config.first()

    /** Returns the durable installation fingerprint, generating and persisting it once if missing. */
    suspend fun getOrCreateFingerprint(): String {
        val existing = store.data.first()[FINGERPRINT]
        if (!existing.isNullOrBlank()) return existing
        val created = "tiviate-" + UUID.randomUUID().toString().replace("-", "")
        store.edit { p ->
            if (p[FINGERPRINT].isNullOrBlank()) {
                p[FINGERPRINT] = created
            }
        }
        return store.data.first()[FINGERPRINT] ?: created
    }

    suspend fun saveServerUrl(serverUrl: String) {
        val norm = app.tiviate.core.streamforge.StreamForgeUrls.normalizeBaseUrl(serverUrl)
        store.edit { it[SERVER_URL] = norm }
    }

    suspend fun savePairing(
        serverUrl: String,
        deviceId: String,
        deviceJwt: String,
        deviceName: String? = null,
        deviceType: String? = null,
        pairedAtMs: Long = System.currentTimeMillis(),
    ) {
        val norm = app.tiviate.core.streamforge.StreamForgeUrls.normalizeBaseUrl(serverUrl)
        val encrypted = crypto.encrypt(deviceJwt)
        store.edit { p ->
            p[SERVER_URL] = norm
            p[DEVICE_ID] = deviceId
            p[DEVICE_JWT_ENC] = encrypted
            if (!deviceName.isNullOrBlank()) p[DEVICE_NAME] = deviceName
            if (!deviceType.isNullOrBlank()) p[DEVICE_TYPE] = deviceType
            p[PAIRED_AT] = pairedAtMs
            p[LAST_DEVICE_SYNC] = pairedAtMs
            p.remove(LAST_DEVICE_ERROR)
            p[NO_ACTIVE_PLAYLISTS] = false
        }
    }

    suspend fun updateSyncMeta(
        deviceName: String? = null,
        deviceType: String? = null,
        lastSyncAt: Long? = null,
        error: String? = null,
        clearError: Boolean = false,
        noActivePlaylists: Boolean? = null,
    ) {
        store.edit { p ->
            if (!deviceName.isNullOrBlank()) p[DEVICE_NAME] = deviceName
            if (!deviceType.isNullOrBlank()) p[DEVICE_TYPE] = deviceType
            if (lastSyncAt != null) p[LAST_DEVICE_SYNC] = lastSyncAt
            if (clearError) p.remove(LAST_DEVICE_ERROR) else if (error != null) p[LAST_DEVICE_ERROR] = error
            if (noActivePlaylists != null) p[NO_ACTIVE_PLAYLISTS] = noActivePlaylists
        }
    }

    suspend fun updateAutoUpdatePrefs(
        autoUpdateEnabled: Boolean? = null,
        deviceSyncIntervalMin: Int? = null,
        playlistSyncOnLaunch: Boolean? = null,
        playlistRefreshIntervalMin: Int? = null,
        epgRefreshIntervalMin: Int? = null,
    ) {
        store.edit { p ->
            if (autoUpdateEnabled != null) p[AUTO_UPDATE_ENABLED] = autoUpdateEnabled
            if (deviceSyncIntervalMin != null) p[DEVICE_SYNC_MIN] = deviceSyncIntervalMin
            if (playlistSyncOnLaunch != null) p[PLAYLIST_SYNC_LAUNCH] = playlistSyncOnLaunch
            if (playlistRefreshIntervalMin != null) p[PLAYLIST_REFRESH_MIN] = playlistRefreshIntervalMin
            if (epgRefreshIntervalMin != null) p[EPG_REFRESH_MIN] = epgRefreshIntervalMin
        }
    }

    /**
     * Clears pairing credentials (`deviceId`, `deviceJwt`) while intentionally PRESERVING
     * `hardwareFingerprint` and `serverUrl` so re-pairing updates the same StreamForge device record.
     */
    suspend fun clearPairing() {
        clearSessionUnlocks()
        store.edit { p ->
            p.remove(DEVICE_ID)
            p.remove(DEVICE_JWT_ENC)
            p.remove(PAIRED_AT)
            p.remove(LAST_DEVICE_ERROR)
            p[NO_ACTIVE_PLAYLISTS] = false
        }
    }

    interface SecretBox {
        fun encrypt(plain: String): String
        fun decrypt(stored: String): String?
    }

    /** AES-256-GCM backed by Android Keystore with graceful fallback when Keystore is unavailable (unit tests). */
    class KeystoreSecretBox(private val alias: String = "tiviate_streamforge_jwt_v1") : SecretBox {
        override fun encrypt(plain: String): String {
            if (plain.isEmpty()) return ""
            return runCatching {
                val key = getOrCreateKey()
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val iv = cipher.iv
                val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                val combined = ByteArray(1 + iv.size + enc.size)
                combined[0] = iv.size.toByte()
                System.arraycopy(iv, 0, combined, 1, iv.size)
                System.arraycopy(enc, 0, combined, 1 + iv.size, enc.size)
                PREFIX_KS + Base64.encodeToString(combined, Base64.NO_WRAP)
            }.getOrElse {
                PREFIX_PLAIN + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }
        }

        override fun decrypt(stored: String): String? {
            if (stored.isEmpty()) return ""
            return when {
                stored.startsWith(PREFIX_KS) -> runCatching {
                    val raw = Base64.decode(stored.removePrefix(PREFIX_KS), Base64.NO_WRAP)
                    val ivLen = raw[0].toInt() and 0xFF
                    val iv = raw.copyOfRange(1, 1 + ivLen)
                    val enc = raw.copyOfRange(1 + ivLen, raw.size)
                    val key = getOrCreateKey()
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                    String(cipher.doFinal(enc), Charsets.UTF_8)
                }.getOrNull()
                stored.startsWith(PREFIX_PLAIN) -> runCatching {
                    String(Base64.decode(stored.removePrefix(PREFIX_PLAIN), Base64.NO_WRAP), Charsets.UTF_8)
                }.getOrNull()
                else -> stored
            }
        }

        private fun getOrCreateKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (ks.getKey(alias, null) as? SecretKey)?.let { return it }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return gen.generateKey()
        }

        companion object {
            private const val ANDROID_KEYSTORE = "AndroidKeyStore"
            private const val TRANSFORMATION = "AES/GCM/NoPadding"
            private const val PREFIX_KS = "ks1:"
            private const val PREFIX_PLAIN = "b64:"
        }
    }

    companion object {
        private val FINGERPRINT = stringPreferencesKey("sf_hardware_fingerprint")
        private val SERVER_URL = stringPreferencesKey("sf_server_url")
        private val DEVICE_ID = stringPreferencesKey("sf_device_id")
        private val DEVICE_NAME = stringPreferencesKey("sf_device_name")
        private val DEVICE_TYPE = stringPreferencesKey("sf_device_type")
        private val DEVICE_JWT_ENC = stringPreferencesKey("sf_device_jwt_enc")
        private val PAIRED_AT = longPreferencesKey("sf_paired_at")
        private val LAST_DEVICE_SYNC = longPreferencesKey("sf_last_device_sync")
        private val LAST_DEVICE_ERROR = stringPreferencesKey("sf_last_device_error")
        private val NO_ACTIVE_PLAYLISTS = booleanPreferencesKey("sf_no_active_playlists")
        private val AUTO_UPDATE_ENABLED = booleanPreferencesKey("sf_auto_update_enabled")
        private val DEVICE_SYNC_MIN = intPreferencesKey("sf_device_sync_min")
        private val PLAYLIST_SYNC_LAUNCH = booleanPreferencesKey("sf_playlist_sync_launch")
        private val PLAYLIST_REFRESH_MIN = intPreferencesKey("sf_playlist_refresh_min")
        private val EPG_REFRESH_MIN = intPreferencesKey("sf_epg_refresh_min")

        fun create(context: Context): StreamForgeStore =
            StreamForgeStore(
                PreferenceDataStoreFactory.create(produceFile = { context.preferencesDataStoreFile("streamforge") }),
                defaultDeviceType = { if (app.tiviate.ui.isTvDevice(context)) "ANDROID_TV" else "GENERIC_M3U" },
            )

        fun forFile(file: File, crypto: SecretBox = KeystoreSecretBox()): StreamForgeStore =
            StreamForgeStore(PreferenceDataStoreFactory.create(produceFile = { file }), crypto = crypto)

        private fun defaultName(): String {
            val model = Build.MODEL?.trim().orEmpty()
            val brand = Build.MANUFACTURER?.trim().orEmpty()
            return when {
                model.isBlank() -> "Android Device"
                brand.isNotBlank() && !model.startsWith(brand, ignoreCase = true) -> "$brand $model"
                else -> model
            }.take(128)
        }
    }
}
