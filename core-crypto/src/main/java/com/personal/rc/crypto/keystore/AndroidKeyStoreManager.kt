package com.personal.rc.crypto.keystore

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Android KeyStore wrapper for hardware TEE / StrongBox key generation and lifecycle management.
 */
class AndroidKeyStoreManager(private val context: Context) {

    companion object {
        private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val MASTER_KEY_ALIAS = "rc_master_storage_key"
        const val AUTH_BINDING_KEY_ALIAS = "rc_biometric_auth_key"
    }

    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply {
        load(null)
    }

    /**
     * Gets or generates an AES-256-GCM master key in hardware KeyStore for securing local preferences/storage.
     */
    @Synchronized
    fun getOrCreateMasterKey(alias: String = MASTER_KEY_ALIAS): SecretKey {
        if (keyStore.containsAlias(alias)) {
            val entry = keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry
            if (entry != null) {
                return entry.secretKey
            }
        }

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE_PROVIDER
        )

        val specBuilder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)

        // Request StrongBox on devices that support it (API 28+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                specBuilder.setIsStrongBoxBacked(true)
            } catch (e: Exception) {
                // StrongBox not available on device, falls back to standard TEE
            }
        }

        try {
            keyGenerator.init(specBuilder.build())
            return keyGenerator.generateKey()
        } catch (e: Exception) {
            // Fallback if StrongBox failed during init
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val fallbackSpec = KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                keyGenerator.init(fallbackSpec)
                return keyGenerator.generateKey()
            }
            throw e
        }
    }

    /**
     * Deletes a cryptographic key entry (used during unpair or Kill Switch execution).
     */
    @Synchronized
    fun deleteKey(alias: String) {
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
    }

    /**
     * Wipes all application keys from Android KeyStore.
     */
    @Synchronized
    fun wipeAllAppKeys() {
        val aliases = keyStore.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (alias.startsWith("rc_")) {
                keyStore.deleteEntry(alias)
            }
        }
    }
}
