package com.personal.rc.crypto.noise

import com.personal.rc.crypto.CryptoConstants
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.crypto.ec.X25519Agreement
import com.personal.rc.crypto.kdf.HkdfSha256
import com.personal.rc.crypto.model.HandshakeResult
import com.personal.rc.crypto.model.KeyPairData
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Noise Protocol Handshake and Pairing SAS verification engine.
 */
object NoiseHandshakeEngine {

    private const val PROTOCOL_NAME = "Noise_IKpsk2_25519_ChaChaPoly_SHA256"

    /**
     * Derives a 6-digit Short Authentication String (SAS) for out-of-band visual verification during pairing.
     */
    fun computeSasCode(
        sharedSecret: ByteArray,
        controllerNonce: ByteArray,
        agentNonce: ByteArray
    ): String {
        val ikm = ByteBuffer.allocate(controllerNonce.size + agentNonce.size)
            .put(controllerNonce)
            .put(agentNonce)
            .array()

        val okm = HkdfSha256.deriveKey(
            salt = sharedSecret,
            ikm = ikm,
            info = "SAS_CODE_DERIVATION".toByteArray(Charsets.UTF_8),
            length = 4
        )

        val intVal = ByteBuffer.wrap(okm).order(ByteOrder.BIG_ENDIAN).int and 0x7FFFFFFF
        val sasNumber = intVal % 1_000_000
        return String.format("%06d", sasNumber)
    }

    /**
     * Computes the signature payload for pairing validation.
     */
    fun createPairingTranscript(
        ephLocal: ByteArray,
        ephRemote: ByteArray,
        nonceLocal: ByteArray,
        nonceRemote: ByteArray
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ephLocal)
        digest.update(ephRemote)
        digest.update(nonceLocal)
        digest.update(nonceRemote)
        return digest.digest()
    }

    /**
     * Executes Noise session key derivation on Initiator (Controller).
     */
    fun initiateSessionHandshake(
        initiatorStatic: KeyPairData,
        initiatorEphemeral: KeyPairData,
        responderStaticPubKey: ByteArray,
        responderEphemeralPubKey: ByteArray,
        psk: ByteArray? = null
    ): HandshakeResult {
        // Ephemeral-Ephemeral ECDH key exchange
        val ee = X25519Agreement.calculateSharedSecret(initiatorEphemeral.privateKey, responderEphemeralPubKey)

        val masterIk = ByteBuffer.allocate(ee.size + initiatorStatic.publicKey.size + responderStaticPubKey.size)
            .put(ee)
            .put(initiatorStatic.publicKey)
            .put(responderStaticPubKey)
            .array()

        val salt = psk ?: PROTOCOL_NAME.toByteArray(Charsets.UTF_8)
        val prk = HkdfSha256.extract(salt, masterIk)

        val txKey = HkdfSha256.expand(prk, "C2A_CIPHER_KEY".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)
        val rxKey = HkdfSha256.expand(prk, "A2C_CIPHER_KEY".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)
        val hHash = HkdfSha256.expand(prk, "HANDSHAKE_HASH".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)

        return HandshakeResult(
            txKey = txKey,
            rxKey = rxKey,
            remoteStaticPublicKey = responderStaticPubKey,
            handshakeHash = hHash
        )
    }

    /**
     * Executes Noise session key derivation on Responder (Agent).
     */
    fun respondSessionHandshake(
        responderStatic: KeyPairData,
        responderEphemeral: KeyPairData,
        initiatorStaticPubKey: ByteArray,
        initiatorEphemeralPubKey: ByteArray,
        psk: ByteArray? = null
    ): HandshakeResult {
        // Ephemeral-Ephemeral ECDH key exchange
        val ee = X25519Agreement.calculateSharedSecret(responderEphemeral.privateKey, initiatorEphemeralPubKey)

        val masterIk = ByteBuffer.allocate(ee.size + initiatorStaticPubKey.size + responderStatic.publicKey.size)
            .put(ee)
            .put(initiatorStaticPubKey)
            .put(responderStatic.publicKey)
            .array()

        val salt = psk ?: PROTOCOL_NAME.toByteArray(Charsets.UTF_8)
        val prk = HkdfSha256.extract(salt, masterIk)

        // Notice inversion: Responder Tx is Agent->Controller (rx on initiator side), Rx is Controller->Agent
        val rxKey = HkdfSha256.expand(prk, "C2A_CIPHER_KEY".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)
        val txKey = HkdfSha256.expand(prk, "A2C_CIPHER_KEY".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)
        val hHash = HkdfSha256.expand(prk, "HANDSHAKE_HASH".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)

        return HandshakeResult(
            txKey = txKey,
            rxKey = rxKey,
            remoteStaticPublicKey = initiatorStaticPubKey,
            handshakeHash = hHash
        )
    }

    /**
     * Computes the transcript hash for session authentication signatures.
     */
    fun createSessionAuthTranscript(
        prefix: String,
        ephLocal: ByteArray,
        timestampMs: Long,
        ephRemote: ByteArray? = null
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(prefix.toByteArray(Charsets.UTF_8))
        digest.update(ephLocal)
        ephRemote?.let { digest.update(it) }
        val timeBytes = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(timestampMs).array()
        digest.update(timeBytes)
        return digest.digest()
    }

    /**
     * Derives fresh directional session keys during a rekey operation.
     */
    fun deriveRekeySessionKeys(
        oldTxKey: ByteArray,
        oldRxKey: ByteArray,
        rekeySharedSecret: ByteArray
    ): Pair<ByteArray, ByteArray> {
        val ikm = ByteBuffer.allocate(oldTxKey.size + oldRxKey.size + rekeySharedSecret.size)
            .put(oldTxKey)
            .put(oldRxKey)
            .put(rekeySharedSecret)
            .array()

        val prk = HkdfSha256.extract("SESSION_REKEY_SALT".toByteArray(Charsets.UTF_8), ikm)
        val newTx = HkdfSha256.expand(prk, "REKEY_TX_KEY".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)
        val newRx = HkdfSha256.expand(prk, "REKEY_RX_KEY".toByteArray(Charsets.UTF_8), CryptoConstants.KEY_SIZE_BYTES)
        return Pair(newTx, newRx)
    }
}
