package com.personal.rc.crypto.ec

import com.personal.rc.crypto.CryptoConstants
import com.personal.rc.crypto.model.KeyPairData
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.agreement.X25519Agreement as BcX25519Agreement
import java.security.SecureRandom

/**
 * RFC 7748 Curve25519 (X25519) Elliptic-Curve Diffie-Hellman Key Agreement.
 */
object X25519Agreement {

    /**
     * Generates a fresh X25519 keypair.
     */
    fun generateKeyPair(secureRandom: SecureRandom = SecureRandom()): KeyPairData {
        val generator = X25519KeyPairGenerator()
        generator.init(X25519KeyGenerationParameters(secureRandom))
        val keyPair = generator.generateKeyPair()

        val priv = (keyPair.private as X25519PrivateKeyParameters).encoded
        val pub = (keyPair.public as X25519PublicKeyParameters).encoded
        return KeyPairData(publicKey = pub, privateKey = priv)
    }

    /**
     * Computes the shared secret from private key and remote public key.
     *
     * @param privateKey local 32-byte X25519 private key
     * @param remotePublicKey remote 32-byte X25519 public key
     * @return 32-byte shared secret
     */
    fun calculateSharedSecret(privateKey: ByteArray, remotePublicKey: ByteArray): ByteArray {
        require(privateKey.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid private key size: ${privateKey.size}" }
        require(remotePublicKey.size == CryptoConstants.KEY_SIZE_BYTES) { "Invalid public key size: ${remotePublicKey.size}" }

        val privParam = X25519PrivateKeyParameters(privateKey, 0)
        val pubParam = X25519PublicKeyParameters(remotePublicKey, 0)

        val agreement = BcX25519Agreement()
        agreement.init(privParam)

        val secret = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(pubParam, secret, 0)
        return secret
    }
}
