package com.personal.rc.crypto.aead

import com.personal.rc.crypto.CryptoConstants
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.GeneralSecurityException

/**
 * High-performance RFC 8439 ChaCha20-Poly1305 AEAD cipher implementation.
 */
class ChaCha20Poly1305Engine {

    /**
     * Encrypts plaintext with associated data.
     *
     * @param key 32-byte symmetric key
     * @param nonce 12-byte nonce (96 bits)
     * @param associatedData optional authenticated data
     * @param plaintext plaintext payload
     * @return ciphertext concatenated with 16-byte Poly1305 authentication tag
     */
    fun encrypt(
        key: ByteArray,
        nonce: ByteArray,
        associatedData: ByteArray?,
        plaintext: ByteArray
    ): ByteArray {
        require(key.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid key size: ${key.size} (expected 32)" }
        require(nonce.size == CryptoConstants.NONCE_SIZE_BYTES) { "Invalid nonce size: ${nonce.size} (expected 12)" }

        val cipher = ChaCha20Poly1305()
        val keyParam = KeyParameter(key)
        val params = AEADParameters(keyParam, CryptoConstants.MAC_SIZE_BYTES * 8, nonce, associatedData)
        cipher.init(true, params)

        val output = ByteArray(cipher.getOutputSize(plaintext.size))
        var outLen = cipher.processBytes(plaintext, 0, plaintext.size, output, 0)
        try {
            outLen += cipher.doFinal(output, outLen)
        } catch (e: Exception) {
            throw GeneralSecurityException("ChaCha20Poly1305 encryption failed", e)
        }

        return if (outLen == output.size) output else output.copyOf(outLen)
    }

    /**
     * Decrypts ciphertext and verifies Poly1305 authentication tag.
     *
     * @param key 32-byte symmetric key
     * @param nonce 12-byte nonce (96 bits)
     * @param associatedData optional authenticated data
     * @param ciphertextWithTag ciphertext + 16-byte Poly1305 tag
     * @return decrypted plaintext
     * @throws GeneralSecurityException if MAC verification fails
     */
    fun decrypt(
        key: ByteArray,
        nonce: ByteArray,
        associatedData: ByteArray?,
        ciphertextWithTag: ByteArray
    ): ByteArray {
        require(key.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid key size: ${key.size} (expected 32)" }
        require(nonce.size == CryptoConstants.NONCE_SIZE_BYTES) { "Invalid nonce size: ${nonce.size} (expected 12)" }
        require(ciphertextWithTag.size >= CryptoConstants.MAC_SIZE_BYTES) { "Ciphertext too short for MAC tag" }

        val cipher = ChaCha20Poly1305()
        val keyParam = KeyParameter(key)
        val params = AEADParameters(keyParam, CryptoConstants.MAC_SIZE_BYTES * 8, nonce, associatedData)
        cipher.init(false, params)

        val output = ByteArray(cipher.getOutputSize(ciphertextWithTag.size))
        var outLen = cipher.processBytes(ciphertextWithTag, 0, ciphertextWithTag.size, output, 0)
        try {
            outLen += cipher.doFinal(output, outLen)
        } catch (e: Exception) {
            throw GeneralSecurityException("ChaCha20Poly1305 MAC tag verification failed (tampered or corrupted frame)", e)
        }

        return if (outLen == output.size) output else output.copyOf(outLen)
    }
}
