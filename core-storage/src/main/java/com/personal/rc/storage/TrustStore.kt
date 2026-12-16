package com.personal.rc.storage

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.crypto.keystore.AndroidKeyStoreManager
import com.personal.rc.crypto.model.KeyPairData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Hardware-backed secure storage for identity keys and pinned trusted peer credentials.
 */
class TrustStore(
    private val context: Context,
    private val keyStoreManager: AndroidKeyStoreManager = AndroidKeyStoreManager(context)
) {
    companion object {
        private const val PREFS_FILE = "rc_secure_trust_store"
        private const val TAG = "TrustStore"
        private const val KEY_LOCAL_PUB = "local_ed25519_pub"
        private const val KEY_LOCAL_PRIV = "local_ed25519_priv"
        private const val KEY_PEER_PUB = "pinned_ed25519_peer_pub"
        private const val KEY_PEER_NAME = "pinned_peer_name"
        private const val KEY_IS_PAIRED = "is_paired"
        private const val KEY_PAIRED_TIME = "paired_timestamp_ms"
        private const val KEY_RELAY_HOST = "relay_host"
        private const val KEY_RELAY_PORT = "relay_port"
        private const val KEY_RELAY_TOKEN = "relay_token"
        private const val KEY_RELAY_ENABLED = "relay_enabled"
        private const val KEY_GUARD_MODE_ENABLED = "guard_mode_enabled"
        private const val KEY_AUTO_CONNECT = "auto_connect_enabled"
        const val DEFAULT_RELAY_PORT = 52443
        private val HEX_TOKEN_REGEX = Regex("^[0-9a-fA-F]{32}$")

        private val _isPairedFlow = MutableStateFlow(false)
        val isPairedFlow: StateFlow<Boolean> = _isPairedFlow.asStateFlow()

        private val _pinnedPeerNameFlow = MutableStateFlow<String?>(null)
        val pinnedPeerNameFlow: StateFlow<String?> = _pinnedPeerNameFlow.asStateFlow()

        private val _relayHostFlow = MutableStateFlow("")
        val relayHostFlow: StateFlow<String> = _relayHostFlow.asStateFlow()

        private val _relayPortFlow = MutableStateFlow(DEFAULT_RELAY_PORT)
        val relayPortFlow: StateFlow<Int> = _relayPortFlow.asStateFlow()

        private val _relayTokenFlow = MutableStateFlow("")
        val relayTokenFlow: StateFlow<String> = _relayTokenFlow.asStateFlow()

        private val _relayEnabledFlow = MutableStateFlow(false)
        val relayEnabledFlow: StateFlow<Boolean> = _relayEnabledFlow.asStateFlow()

        private val _guardModeEnabledFlow = MutableStateFlow(false)
        val guardModeEnabledFlow: StateFlow<Boolean> = _guardModeEnabledFlow.asStateFlow()

        private val _autoConnectEnabledFlow = MutableStateFlow(false)
        val autoConnectEnabledFlow: StateFlow<Boolean> = _autoConnectEnabledFlow.asStateFlow()
    }

    val isPairedFlow: StateFlow<Boolean> get() = Companion.isPairedFlow
    val pinnedPeerNameFlow: StateFlow<String?> get() = Companion.pinnedPeerNameFlow
    val relayHostFlow: StateFlow<String> get() = Companion.relayHostFlow
    val relayPortFlow: StateFlow<Int> get() = Companion.relayPortFlow
    val relayTokenFlow: StateFlow<String> get() = Companion.relayTokenFlow
    val relayEnabledFlow: StateFlow<Boolean> get() = Companion.relayEnabledFlow
    val guardModeEnabledFlow: StateFlow<Boolean> get() = Companion.guardModeEnabledFlow
    val autoConnectEnabledFlow: StateFlow<Boolean> get() = Companion.autoConnectEnabledFlow

    private val sharedPreferences: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context, AndroidKeyStoreManager.MASTER_KEY_ALIAS)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            context,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    init {
        syncFlows()
    }

    @Synchronized
    fun syncFlows() {
        try {
            _isPairedFlow.value = isPaired()
            _pinnedPeerNameFlow.value = getPinnedPeerName()
            _relayHostFlow.value = getRelayHost()
            _relayPortFlow.value = getRelayPort()
            _relayTokenFlow.value = getRelayToken()
            _relayEnabledFlow.value = isRelayEnabled()
            _guardModeEnabledFlow.value = isGuardModeEnabled()
            _autoConnectEnabledFlow.value = isAutoConnectEnabled()
        } catch (e: Exception) {
            Log.e(TAG, "Failed syncing TrustStore flows: ${e.message}", e)
        }
    }

    /**
     * Gets existing local identity or generates and securely saves a new one.
     */
    @Synchronized
    fun getOrCreateLocalIdentity(): KeyPairData {
        val existing = getLocalIdentity()
        if (existing != null) {
            return existing
        }

        val freshKeyPair = Ed25519Signer.generateKeyPair()
        saveLocalIdentity(freshKeyPair)
        return freshKeyPair
    }

    @Synchronized
    fun saveLocalIdentity(keyPair: KeyPairData) {
        sharedPreferences.edit()
            .putString(KEY_LOCAL_PUB, Base64.encodeToString(keyPair.publicKey, Base64.NO_WRAP))
            .putString(KEY_LOCAL_PRIV, Base64.encodeToString(keyPair.privateKey, Base64.NO_WRAP))
            .commit()
    }

    @Synchronized
    fun getLocalIdentity(): KeyPairData? {
        val pubStr = sharedPreferences.getString(KEY_LOCAL_PUB, null) ?: return null
        val privStr = sharedPreferences.getString(KEY_LOCAL_PRIV, null) ?: return null
        return KeyPairData(
            publicKey = Base64.decode(pubStr, Base64.NO_WRAP),
            privateKey = Base64.decode(privStr, Base64.NO_WRAP)
        )
    }

    @Synchronized
    fun pinPeer(peerPublicKey: ByteArray, peerName: String) {
        sharedPreferences.edit()
            .putString(KEY_PEER_PUB, Base64.encodeToString(peerPublicKey, Base64.NO_WRAP))
            .putString(KEY_PEER_NAME, peerName)
            .putBoolean(KEY_IS_PAIRED, true)
            .putLong(KEY_PAIRED_TIME, System.currentTimeMillis())
            .commit()
        _isPairedFlow.value = true
        _pinnedPeerNameFlow.value = peerName
    }

    @Synchronized
    fun getPinnedPeerPublicKey(): ByteArray? {
        val peerStr = sharedPreferences.getString(KEY_PEER_PUB, null) ?: return null
        return Base64.decode(peerStr, Base64.NO_WRAP)
    }

    @Synchronized
    fun getPinnedPeerName(): String? {
        return sharedPreferences.getString(KEY_PEER_NAME, null)
    }

    @Synchronized
    fun isPaired(): Boolean {
        return getPinnedPeerPublicKey() != null
    }

    @Synchronized
    fun isPeerTrusted(candidatePublicKey: ByteArray): Boolean {
        val pinned = getPinnedPeerPublicKey() ?: return false
        return MessageDigest.isEqual(pinned, candidatePublicKey)
    }

    @Synchronized
    fun getRelayHost(): String {
        return sharedPreferences.getString(KEY_RELAY_HOST, "") ?: ""
    }

    @Synchronized
    fun getRelayPort(): Int {
        return sharedPreferences.getInt(KEY_RELAY_PORT, DEFAULT_RELAY_PORT)
    }

    @Synchronized
    fun getRelayToken(): String {
        return sharedPreferences.getString(KEY_RELAY_TOKEN, "") ?: ""
    }

    @Synchronized
    fun getOrCreateRelayToken(): String {
        val existing = getRelayToken()
        if (existing.isNotBlank()) {
            return existing
        }
        return generateNewRelayToken()
    }

    @Synchronized
    fun getLastRelayHost(): String = getRelayHost()

    @Synchronized
    fun getLastRelayPort(): Int = getRelayPort()

    @Synchronized
    fun getLastRoomToken(): String = getRelayToken()

    @Synchronized
    fun hasSavedRelayTarget(): Boolean {
        return isPaired() &&
            getRelayHost().isNotBlank() &&
            HEX_TOKEN_REGEX.matches(getRelayToken().trim())
    }

    @Synchronized
    fun generateNewRelayToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        sharedPreferences.edit()
            .putString(KEY_RELAY_TOKEN, hex)
            .commit()
        _relayTokenFlow.value = hex
        return hex
    }

    @Synchronized
    fun isRelayEnabled(): Boolean {
        return sharedPreferences.getBoolean(KEY_RELAY_ENABLED, false)
    }

    @Synchronized
    fun saveRelayConfig(
        host: String,
        port: Int = DEFAULT_RELAY_PORT,
        token: String,
        enabled: Boolean? = null
    ) {
        val cleanHost = host.trim()
        val cleanPort = port.coerceIn(1, 65535)
        val cleanToken = token.trim().lowercase()
        val editor = sharedPreferences.edit()
            .putString(KEY_RELAY_HOST, cleanHost)
            .putInt(KEY_RELAY_PORT, cleanPort)
            .putString(KEY_RELAY_TOKEN, cleanToken)
        if (enabled != null) {
            editor.putBoolean(KEY_RELAY_ENABLED, enabled)
        }
        editor.commit()

        _relayHostFlow.value = cleanHost
        _relayPortFlow.value = cleanPort
        _relayTokenFlow.value = cleanToken
        if (enabled != null) {
            _relayEnabledFlow.value = enabled
        }
    }

    @Synchronized
    fun setRelayEnabled(enabled: Boolean) {
        sharedPreferences.edit()
            .putBoolean(KEY_RELAY_ENABLED, enabled)
            .commit()
        _relayEnabledFlow.value = enabled
    }

    @Synchronized
    fun isGuardModeEnabled(): Boolean {
        return sharedPreferences.getBoolean(KEY_GUARD_MODE_ENABLED, false)
    }

    @Synchronized
    fun setGuardModeEnabled(enabled: Boolean) {
        sharedPreferences.edit()
            .putBoolean(KEY_GUARD_MODE_ENABLED, enabled)
            .commit()
        _guardModeEnabledFlow.value = enabled
    }

    @Synchronized
    fun isAutoConnectEnabled(): Boolean {
        return sharedPreferences.getBoolean(KEY_AUTO_CONNECT, false)
    }

    @Synchronized
    fun setAutoConnectEnabled(enabled: Boolean) {
        sharedPreferences.edit()
            .putBoolean(KEY_AUTO_CONNECT, enabled)
            .commit()
        _autoConnectEnabledFlow.value = enabled
    }

    @Synchronized
    fun unpair() {
        sharedPreferences.edit()
            .remove(KEY_PEER_PUB)
            .remove(KEY_PEER_NAME)
            .putBoolean(KEY_IS_PAIRED, false)
            .remove(KEY_PAIRED_TIME)
            .commit()
        _isPairedFlow.value = false
        _pinnedPeerNameFlow.value = null
    }

    /**
     * Emergency Kill Switch Action: Wipes all keys, trusted peers, and KeyStore entries.
     */
    @Synchronized
    fun wipeAll() {
        sharedPreferences.edit().clear().commit()
        keyStoreManager.wipeAllAppKeys()
        _isPairedFlow.value = false
        _pinnedPeerNameFlow.value = null
        _relayHostFlow.value = ""
        _relayPortFlow.value = DEFAULT_RELAY_PORT
        _relayTokenFlow.value = ""
        _relayEnabledFlow.value = false
        _guardModeEnabledFlow.value = false
        _autoConnectEnabledFlow.value = false
    }
}
