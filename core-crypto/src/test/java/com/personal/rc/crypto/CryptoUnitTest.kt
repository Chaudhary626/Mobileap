package com.personal.rc.crypto

import com.personal.rc.crypto.aead.ChaCha20Poly1305Engine
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.crypto.ec.X25519Agreement
import com.personal.rc.crypto.kdf.HkdfSha256
import com.personal.rc.crypto.model.KeyPairData
import com.personal.rc.crypto.model.SecureKey
import com.personal.rc.crypto.noise.NoiseCipherState
import com.personal.rc.crypto.noise.NoiseHandshakeEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.Arrays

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
    fun testHkdfSha256DifferentInfoProducesDifferentKey() {
        val ikm = "shared_key_material".toByteArray()
        val salt = "salt".toByteArray()

        val key1 = HkdfSha256.deriveKey(salt, ikm, "Info1".toByteArray(), 32)
        val key2 = HkdfSha256.deriveKey(salt, ikm, "Info2".toByteArray(), 32)

        assertFalse(key1.contentEquals(key2))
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

    @Test(expected = GeneralSecurityException::class)
    fun testChaCha20Poly1305AssociatedDataTamperDetection() {
        val cipher = ChaCha20Poly1305Engine()
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { it.toByte() }
        val plaintext = "Secret Command".toByteArray(Charsets.UTF_8)
        val ad = "HEADER_AD_CORRECT".toByteArray(Charsets.UTF_8)
        val tamperedAd = "HEADER_AD_TAMPERED".toByteArray(Charsets.UTF_8)

        val ciphertextWithTag = cipher.encrypt(key, nonce, ad, plaintext)

        // Attempting to decrypt with tampered AD must fail
        cipher.decrypt(key, nonce, tamperedAd, ciphertextWithTag)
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
    fun testX25519DifferentKeypairsProduceDifferentSecrets() {
        val alice = X25519Agreement.generateKeyPair()
        val bob1 = X25519Agreement.generateKeyPair()
        val bob2 = X25519Agreement.generateKeyPair()

        val secret1 = X25519Agreement.calculateSharedSecret(alice.privateKey, bob1.publicKey)
        val secret2 = X25519Agreement.calculateSharedSecret(alice.privateKey, bob2.publicKey)

        assertFalse(secret1.contentEquals(secret2))
    }

    @Test
    fun testEd25519KeyGenerationProperties() {
        val keyPair = Ed25519Signer.generateKeyPair()
        assertNotNull(keyPair.publicKey)
        assertNotNull(keyPair.privateKey)
        assertEquals(32, keyPair.publicKey.size)
        assertEquals(32, keyPair.privateKey.size)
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
    fun testEd25519TamperedSignatureFails() {
        val keyPair = Ed25519Signer.generateKeyPair()
        val message = "IMPORTANT_SECURITY_PAYLOAD".toByteArray(Charsets.UTF_8)
        val signature = Ed25519Signer.sign(keyPair.privateKey, message)

        // Flip one byte in the signature
        signature[10] = (signature[10].toInt() xor 0xFF).toByte()

        val isValid = Ed25519Signer.verify(keyPair.publicKey, message, signature)
        assertFalse(isValid)
    }

    @Test
    fun testEd25519WrongPublicKeyFails() {
        val signerKeyPair = Ed25519Signer.generateKeyPair()
        val otherKeyPair = Ed25519Signer.generateKeyPair()
        val message = "TEST_MESSAGE_FOR_AUTHENTICATION".toByteArray(Charsets.UTF_8)

        val signature = Ed25519Signer.sign(signerKeyPair.privateKey, message)

        val isValid = Ed25519Signer.verify(otherKeyPair.publicKey, message, signature)
        assertFalse(isValid)
    }

    @Test
    fun testSasCodeDerivationMatchesOnBothSides() {
        val sharedSecret = ByteArray(32) { 42.toByte() }
        val nonceC = ByteArray(16) { 1.toByte() }
        val nonceA = ByteArray(16) { 2.toByte() }

        val sasController = NoiseHandshakeEngine.computeSasCode(sharedSecret, nonceC, nonceA)
        val sasAgent = NoiseHandshakeEngine.computeSasCode(sharedSecret, nonceC, nonceA)

        assertEquals(6, sasController.length)
        assertTrue(sasController.all { it.isDigit() })
        assertEquals(sasController, sasAgent)
    }

    @Test
    fun testSasCodeMismatchOnAlteredNoncesOrSecret() {
        val sharedSecret = ByteArray(32) { 42.toByte() }
        val nonceC = ByteArray(16) { 1.toByte() }
        val nonceA = ByteArray(16) { 2.toByte() }

        val alteredNonceC = ByteArray(16) { 99.toByte() }
        val alteredSecret = ByteArray(32) { 99.toByte() }

        val originalSas = NoiseHandshakeEngine.computeSasCode(sharedSecret, nonceC, nonceA)
        val alteredNonceSas = NoiseHandshakeEngine.computeSasCode(sharedSecret, alteredNonceC, nonceA)
        val alteredSecretSas = NoiseHandshakeEngine.computeSasCode(alteredSecret, nonceC, nonceA)

        assertNotEquals(originalSas, alteredNonceSas)
        assertNotEquals(originalSas, alteredSecretSas)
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

        // Ensure Tx and Rx keys are distinct (bidirectional separation)
        assertFalse(controllerResult.txKey.contentEquals(controllerResult.rxKey))

        // Test bi-directional encrypted transport with NoiseCipherState
        val controllerTx = NoiseCipherState(controllerResult.txKey)
        val agentRx = NoiseCipherState(agentResult.rxKey)

        val plaintext = "TAP(x=540, y=960)".toByteArray(Charsets.UTF_8)
        val (seq, ciphertext) = controllerTx.encrypt(null, plaintext)

        val decrypted = agentRx.decrypt(seq, null, ciphertext)
        assertArrayEquals(plaintext, decrypted)

        // Test Agent Tx -> Controller Rx
        val agentTx = NoiseCipherState(agentResult.txKey)
        val controllerRx = NoiseCipherState(controllerResult.rxKey)

        val agentMsg = "SCREEN_FRAME_ACK".toByteArray(Charsets.UTF_8)
        val (agentSeq, agentCiphertext) = agentTx.encrypt(null, agentMsg)
        val agentDecrypted = controllerRx.decrypt(agentSeq, null, agentCiphertext)
        assertArrayEquals(agentMsg, agentDecrypted)
    }

    @Test
    fun testKeyPairDataDestroyZeroizesPrivateKey() {
        val originalPriv = ByteArray(32) { (it + 1).toByte() }
        val originalPub = ByteArray(32) { (it + 50).toByte() }
        val keyPair = KeyPairData(publicKey = originalPub, privateKey = originalPriv)

        val zeroBytes = ByteArray(32) { 0 }
        assertFalse(keyPair.privateKey.contentEquals(zeroBytes))

        keyPair.destroy()

        assertTrue(keyPair.privateKey.contentEquals(zeroBytes))
        assertFalse(keyPair.publicKey.contentEquals(zeroBytes)) // Pub key intact
    }

    @Test
    fun testHandshakeResultDestroyZeroizesSymmetricKeys() {
        val tx = ByteArray(32) { 1.toByte() }
        val rx = ByteArray(32) { 2.toByte() }
        val staticPub = ByteArray(32) { 3.toByte() }
        val hash = ByteArray(32) { 4.toByte() }

        val result = com.personal.rc.crypto.model.HandshakeResult(
            txKey = tx,
            rxKey = rx,
            remoteStaticPublicKey = staticPub,
            handshakeHash = hash
        )

        val zeroBytes = ByteArray(32) { 0 }
        result.destroy()

        assertTrue(result.txKey.contentEquals(zeroBytes))
        assertTrue(result.rxKey.contentEquals(zeroBytes))
    }

    @Test
    fun testSecureKeyZeroization() {
        val raw = ByteArray(32) { 7.toByte() }
        val secureKey = SecureKey(raw)

        val zeroBytes = ByteArray(32) { 0 }
        assertFalse(raw.contentEquals(zeroBytes))

        secureKey.destroy()
        assertTrue(raw.contentEquals(zeroBytes))
    }

    @Test
    fun testSessionAuthTranscriptGeneration() {
        val eph = ByteArray(32) { (it + 1).toByte() }
        val time = 1700000000000L
        val transcript1 = NoiseHandshakeEngine.createSessionAuthTranscript("AUTH_INIT:", eph, time)
        val transcript2 = NoiseHandshakeEngine.createSessionAuthTranscript("AUTH_INIT:", eph, time)

        assertEquals(32, transcript1.size)
        assertArrayEquals(transcript1, transcript2)

        val transcriptDiffPrefix = NoiseHandshakeEngine.createSessionAuthTranscript("AUTH_RESP:", eph, time)
        assertFalse(transcript1.contentEquals(transcriptDiffPrefix))

        val transcriptDiffTime = NoiseHandshakeEngine.createSessionAuthTranscript("AUTH_INIT:", eph, time + 1000)
        assertFalse(transcript1.contentEquals(transcriptDiffTime))
    }

    @Test
    fun testDeriveRekeySessionKeys() {
        val oldTx = ByteArray(32) { 1.toByte() }
        val oldRx = ByteArray(32) { 2.toByte() }
        val sharedSecret = ByteArray(32) { 3.toByte() }

        val (newTx, newRx) = NoiseHandshakeEngine.deriveRekeySessionKeys(oldTx, oldRx, sharedSecret)
        assertEquals(32, newTx.size)
        assertEquals(32, newRx.size)
        assertFalse(newTx.contentEquals(oldTx))
        assertFalse(newRx.contentEquals(oldRx))
        assertFalse(newTx.contentEquals(newRx))
    }

    @Test
    fun testNoiseCipherStateRekeyWithKeyResetsSequence() {
        val key1 = ByteArray(32) { 10.toByte() }
        val cipherState = NoiseCipherState(key1)

        val (seq1, _) = cipherState.encrypt(null, "Msg1".toByteArray())
        val (seq2, _) = cipherState.encrypt(null, "Msg2".toByteArray())
        assertEquals(0L, seq1)
        assertEquals(1L, seq2)

        val key2 = ByteArray(32) { 20.toByte() }
        cipherState.rekeyWithKey(key2)

        val (seqAfterRekey, _) = cipherState.encrypt(null, "MsgAfterRekey".toByteArray())
        assertEquals(0L, seqAfterRekey)
    }
}
