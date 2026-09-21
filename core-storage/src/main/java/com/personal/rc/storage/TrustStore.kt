package com.personal.rc.storage

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.crypto.keystore.AndroidKeyStoreManager
import com.personal.rc.crypto.model.KeyPairData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

/**
 * Hardware-backed secure storage for identity keys and pinned trusted peer credentials.
 */
class TrustStore(
    private val context: Context,
    private val keyStoreManager: AndroidKeyStoreManager = AndroidKeyStoreManager(context)
) {
    companion object {
        private const val PREFS_FILE = "rc_secure_trust_store"
        private const val KEY_LOCAL_PUB = "local_ed25519_pub"
        private const val KEY_LOCAL_PRIV = "local_ed25519_priv"
        private const val KEY_PEER_PUB = "pinned_ed25519_peer_pub"
        private const val KEY_PEER_NAME = "pinned_peer_name"
        private const val KEY_PAIRED_TIME = "paired_timestamp_ms"

        private val _isPairedFlow = MutableStateFlow(false)
        val isPairedFlow: StateFlow<Boolean> = _isPairedFlow.asStateFlow()

        private val _pinnedPeerNameFlow = MutableStateFlow<String?>(null)
        val pinnedPeerNameFlow: StateFlow<String?> = _pinnedPeerNameFlow.asStateFlow()
    }

    val isPairedFlow: StateFlow<Boolean> get() = Companion.isPairedFlow
    val pinnedPeerNameFlow: StateFlow<String?> get() = Companion.pinnedPeerNameFlow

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
        } catch (_: Exception) {}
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
            .apply()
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
            .putLong(KEY_PAIRED_TIME, System.currentTimeMillis())
            .apply()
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
    fun unpair() {
        sharedPreferences.edit()
            .remove(KEY_PEER_PUB)
            .remove(KEY_PEER_NAME)
            .remove(KEY_PAIRED_TIME)
            .apply()
        _isPairedFlow.value = false
        _pinnedPeerNameFlow.value = null
    }

    /**
     * Emergency Kill Switch Action: Wipes all keys, trusted peers, and KeyStore entries.
     */
    @Synchronized
    fun wipeAll() {
        sharedPreferences.edit().clear().apply()
        keyStoreManager.wipeAllAppKeys()
        _isPairedFlow.value = false
        _pinnedPeerNameFlow.value = null
    }
}
