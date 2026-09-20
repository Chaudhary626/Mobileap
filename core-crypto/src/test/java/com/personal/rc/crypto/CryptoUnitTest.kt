package com.personal.rc.crypto

import com.personal.rc.crypto.aead.ChaCha20Poly1305Engine
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.crypto.ec.X25519Agreement
import com.personal.rc.crypto.kdf.HkdfSha256
import com.personal.rc.crypto.noise.NoiseCipherState
import com.personal.rc.crypto.noise.NoiseHandshakeEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.SecureRandom

class CryptoUnitTest {

    @Test
    fun testHkdfSha256BasicDerivation() {
        val ikm = "input_key_material_0123456789".toByteArray()
        val salt = "salt_value_9876543210".toByteArray()
        val info = "custom_application_info".toByteArray()

        val derived1 = HkdfSha256.deriveKey(salt, ikm, info, 32)
        val derived2 = HkdfSha256.deriveKey(salt, ikm, info, 32)

        assertEquals(32, derived1.size)
        assertArrayEquals(derived1, derived2)
    }

    @Test
    fun testChaCha20Poly1305EncryptDecrypt() {
        val cipher = ChaCha20Poly1305Engine()
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { (it + 5).toByte() }
        val plaintext = "Hello Secure Android Channel!".toByteArray(Charsets.UTF_8)
        val ad = "HEADER_AD_METADATA".toByteArray(Charsets.UTF_8)

        val ciphertextWithTag = cipher.encrypt(key, nonce, ad, plaintext)
        assertEquals(plaintext.size + 16, ciphertextWithTag.size)

        val decrypted = cipher.decrypt(key, nonce, ad, ciphertextWithTag)
        assertArrayEquals(plaintext, decrypted)
    }

    @Test(expected = GeneralSecurityException::class)
    fun testChaCha20Poly1305TamperDetection() {
        val cipher = ChaCha20Poly1305Engine()
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { it.toByte() }
        val plaintext = "Secret Command".toByteArray(Charsets.UTF_8)

        val ciphertextWithTag = cipher.encrypt(key, nonce, null, plaintext)
        // Flip one bit in the ciphertext
        ciphertextWithTag[0] = (ciphertextWithTag[0].toInt() xor 0x01).toByte()

        // Should throw GeneralSecurityException because Poly1305 MAC tag fails
        cipher.decrypt(key, nonce, null, ciphertextWithTag)
    }

    @Test
    fun testX25519KeyAgreement() {
        val alice = X25519Agreement.generateKeyPair()
        val bob = X25519Agreement.generateKeyPair()

        val secretAlice = X25519Agreement.calculateSharedSecret(alice.privateKey, bob.publicKey)
        val secretBob = X25519Agreement.calculateSharedSecret(bob.privateKey, alice.publicKey)

        assertEquals(32, secretAlice.size)
        assertArrayEquals(secretAlice, secretBob)
    }

    @Test
    fun testEd25519SigningAndVerification() {
        val keyPair = Ed25519Signer.generateKeyPair()
        val message = "AUTHENTICATED_KILL_REQUEST_NONCE_123456".toByteArray(Charsets.UTF_8)

        val signature = Ed25519Signer.sign(keyPair.privateKey, message)
        assertEquals(64, signature.size)

        val isValid = Ed25519Signer.verify(keyPair.publicKey, message, signature)
        assertTrue(isValid)

        val tamperedMessage = "AUTHENTICATED_KILL_REQUEST_NONCE_123457".toByteArray(Charsets.UTF_8)
        val isInvalid = Ed25519Signer.verify(keyPair.publicKey, tamperedMessage, signature)
        assertFalse(isInvalid)
    }

    @Test
    fun testSasCodeDerivationMatchesOnBothSides() {
        val sharedSecret = ByteArray(32) { 42.toByte() }
        val nonceC = ByteArray(16) { 1.toByte() }
        val nonceA = ByteArray(16) { 2.toByte() }

        val sasController = NoiseHandshakeEngine.computeSasCode(sharedSecret, nonceC, nonceA)
        val sasAgent = NoiseHandshakeEngine.computeSasCode(sharedSecret, nonceC, nonceA)

        assertEquals(6, sasController.length)
        assertEquals(sasController, sasAgent)
    }

    @Test
    fun testNoiseHandshakeEndToEnd() {
        // Initiator (Controller)
        val controllerStatic = X25519Agreement.generateKeyPair()
        val controllerEphemeral = X25519Agreement.generateKeyPair()

        // Responder (Agent)
        val agentStatic = X25519Agreement.generateKeyPair()
        val agentEphemeral = X25519Agreement.generateKeyPair()

        // Controller executes handshake
        val controllerResult = NoiseHandshakeEngine.initiateSessionHandshake(
            initiatorStatic = controllerStatic,
            initiatorEphemeral = controllerEphemeral,
            responderStaticPubKey = agentStatic.publicKey,
            responderEphemeralPubKey = agentEphemeral.publicKey
        )

        // Agent executes handshake
        val agentResult = NoiseHandshakeEngine.respondSessionHandshake(
            responderStatic = agentStatic,
            responderEphemeral = agentEphemeral,
            initiatorStaticPubKey = controllerStatic.publicKey,
            initiatorEphemeralPubKey = controllerEphemeral.publicKey
        )

        // Verify keys match: Controller Tx == Agent Rx, Agent Tx == Controller Rx
        assertArrayEquals(controllerResult.txKey, agentResult.rxKey)
        assertArrayEquals(controllerResult.rxKey, agentResult.txKey)
        assertArrayEquals(controllerResult.handshakeHash, agentResult.handshakeHash)

        // Test bi-directional encrypted transport with NoiseCipherState
        val controllerTx = NoiseCipherState(controllerResult.txKey)
        val agentRx = NoiseCipherState(agentResult.rxKey)

        val plaintext = "TAP(x=540, y=960)".toByteArray(Charsets.UTF_8)
        val (seq, ciphertext) = controllerTx.encrypt(null, plaintext)

        val decrypted = agentRx.decrypt(seq, null, ciphertext)
        assertArrayEquals(plaintext, decrypted)
    }
}
