package com.personal.rc.crypto.model

import java.util.Arrays

/**
 * Encapsulates an asymmetric keypair with secure zeroization support.
 */
data class KeyPairData(
    val publicKey: ByteArray,
    val privateKey: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as KeyPairData
        return publicKey.contentEquals(other.publicKey) && privateKey.contentEquals(other.privateKey)
    }

    override fun hashCode(): Int {
        var result = publicKey.contentHashCode()
        result = 31 * result + privateKey.contentHashCode()
        return result
    }

    /**
     * Wipes the private key from memory.
     */
    fun destroy() {
        Arrays.fill(privateKey, 0.toByte())
    }
}

/**
 * Secure container for active symmetric cipher keys.
 */
class SecureKey(private val keyBytes: ByteArray) {
    val bytes: ByteArray get() = keyBytes.copyOf()

    fun copyInto(destination: ByteArray, destOffset: Int = 0) {
        System.arraycopy(keyBytes, 0, destination, destOffset, keyBytes.size)
    }

    fun destroy() {
        Arrays.fill(keyBytes, 0.toByte())
    }
}

/**
 * Result of a successful Noise Protocol handshake.
 */
data class HandshakeResult(
    val txKey: ByteArray,
    val rxKey: ByteArray,
    val remoteStaticPublicKey: ByteArray,
    val handshakeHash: ByteArray
) {
    fun destroy() {
        Arrays.fill(txKey, 0.toByte())
        Arrays.fill(rxKey, 0.toByte())
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as HandshakeResult
        return txKey.contentEquals(other.txKey) &&
                rxKey.contentEquals(other.rxKey) &&
                remoteStaticPublicKey.contentEquals(other.remoteStaticPublicKey) &&
                handshakeHash.contentEquals(other.handshakeHash)
    }

    override fun hashCode(): Int {
        var result = txKey.contentHashCode()
        result = 31 * result + rxKey.contentHashCode()
        result = 31 * result + remoteStaticPublicKey.contentHashCode()
        result = 31 * result + handshakeHash.contentHashCode()
        return result
    }
}
