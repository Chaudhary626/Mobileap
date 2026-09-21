package com.personal.rc.crypto.noise

import com.personal.rc.crypto.CryptoConstants
import com.personal.rc.crypto.aead.ChaCha20Poly1305Engine
import com.personal.rc.crypto.kdf.HkdfSha256
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.atomic.AtomicLong

/**
 * Maintains symmetric encryption state, sequence numbering, and rekeying.
 */
class NoiseCipherState(
    initialKey: ByteArray
) {
    private val cipherEngine = ChaCha20Poly1305Engine()
    private var key: ByteArray = initialKey.copyOf()
    private val sequenceNumber = AtomicLong(0L)
    private var lastRekeyTime = System.currentTimeMillis()
    private var messagesSinceRekey = 0L

    init {
        require(initialKey.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid key size: ${initialKey.size}" }
    }

    val currentSequenceNumber: Long get() = sequenceNumber.get()

    /**
     * Encrypts plaintext with associated data and automatically increments the sequence number.
     *
     * @return Pair of (assigned sequence number, ciphertext with Poly1305 MAC tag)
     */
    @Synchronized
    fun encrypt(associatedData: ByteArray?, plaintext: ByteArray): Pair<Long, ByteArray> {
        val seq = sequenceNumber.getAndIncrement()
        val nonce = formatNonce(seq)
        val ciphertextWithTag = cipherEngine.encrypt(key, nonce, associatedData, plaintext)
        messagesSinceRekey++

        return Pair(seq, ciphertextWithTag)
    }

    /**
     * Decrypts ciphertext with associated data using an explicit sequence number.
     */
    @Synchronized
    fun decrypt(sequenceNumber: Long, associatedData: ByteArray?, ciphertextWithTag: ByteArray): ByteArray {
        val nonce = formatNonce(sequenceNumber)
        return cipherEngine.decrypt(key, nonce, associatedData, ciphertextWithTag)
    }

    /**
     * Replaces the current symmetric key with a newly negotiated key and resets sequence state.
     */
    @Synchronized
    fun rekeyWithKey(newKey: ByteArray) {
        require(newKey.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid new key size: ${newKey.size}" }
        Arrays.fill(key, 0.toByte())
        key = newKey.copyOf()
        sequenceNumber.set(0L)
        lastRekeyTime = System.currentTimeMillis()
        messagesSinceRekey = 0L
    }

    /**
     * Derives a fresh symmetric key via HKDF ratchet and resets sequence state.
     */
    @Synchronized
    fun rekey() {
        val newKey = HkdfSha256.expand(key, "REKEY_RATCHET".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)
        Arrays.fill(key, 0.toByte())
        key = newKey
        sequenceNumber.set(0L)
        lastRekeyTime = System.currentTimeMillis()
        messagesSinceRekey = 0L
    }

    fun isRekeyNeeded(): Boolean {
        val timeElapsed = System.currentTimeMillis() - lastRekeyTime
        return messagesSinceRekey >= CryptoConstants.REKEY_PACKET_THRESHOLD || timeElapsed >= CryptoConstants.REKEY_TIME_THRESHOLD_MS
    }

    private fun formatNonce(seq: Long): ByteArray {
        val buffer = ByteBuffer.allocate(CryptoConstants.NONCE_SIZE_BYTES)
        buffer.order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(0) // 4 leading zero bytes
        buffer.putLong(seq) // 8-byte sequence number
        return buffer.array()
    }

    /**
     * Securely destroys the key material in RAM.
     */
    @Synchronized
    fun destroy() {
        Arrays.fill(key, 0.toByte())
    }
}
