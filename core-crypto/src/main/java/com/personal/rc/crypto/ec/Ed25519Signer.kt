package com.personal.rc.crypto.ec

import com.personal.rc.crypto.CryptoConstants
import com.personal.rc.crypto.model.KeyPairData
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer as BcEd25519Signer
import java.security.SecureRandom

/**
 * RFC 8032 Ed25519 Digital Signature Algorithm.
 */
object Ed25519Signer {

    /**
     * Generates a fresh Ed25519 keypair.
     */
    fun generateKeyPair(secureRandom: SecureRandom = SecureRandom()): KeyPairData {
        val generator = Ed25519KeyPairGenerator()
        generator.init(Ed25519KeyGenerationParameters(secureRandom))
        val keyPair = generator.generateKeyPair()

        val priv = (keyPair.private as Ed25519PrivateKeyParameters).encoded
        val pub = (keyPair.public as Ed25519PublicKeyParameters).encoded
        return KeyPairData(publicKey = pub, privateKey = priv)
    }

    /**
     * Signs data using the local Ed25519 private key.
     *
     * @param privateKey local 32-byte Ed25519 private key
     * @param message byte array to sign
     * @return 64-byte Ed25519 signature
     */
    fun sign(privateKey: ByteArray, message: ByteArray): ByteArray {
        require(privateKey.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid private key size: ${privateKey.size}" }

        val signer = BcEd25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(privateKey, 0))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    /**
     * Verifies an Ed25519 signature against a public key and message.
     *
     * @param publicKey remote 32-byte Ed25519 public key
     * @param message original byte array
     * @param signature 64-byte signature to verify
     * @return true if valid signature, false otherwise
     */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != CryptoConstants.KEY_SIZE_BYTES || signature.size != CryptoConstants.ED25519_SIG_SIZE_BYTES) {
            return false
        }
        return try {
            val verifier = BcEd25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            verifier.update(message, 0, message.size)
            verifier.verifySignature(signature)
        } catch (e: Exception) {
            false
        }
    }
}
