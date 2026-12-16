package com.personal.rc.network.session

import android.util.Base64
import android.util.Log
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.crypto.ec.X25519Agreement
import com.personal.rc.crypto.model.KeyPairData
import com.personal.rc.crypto.noise.NoiseHandshakeEngine
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.frame.ProtocolFrame
import com.personal.rc.protocol.frame.ProtocolHeader
import com.personal.rc.protocol.model.PairComplete
import com.personal.rc.protocol.model.PairConfirm
import com.personal.rc.protocol.model.PairRequest
import com.personal.rc.protocol.model.PairResponse
import com.personal.rc.storage.TrustStore
import com.personal.rc.storage.audit.SecurityAuditLogger
import com.personal.rc.storage.audit.SecurityEvent
import com.personal.rc.storage.audit.SecurityEventType
import com.personal.rc.storage.audit.SecuritySeverity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom

sealed class PairingStatus {
    object Idle : PairingStatus()
    data class WaitingForSasConfirmation(val sasCode: String) : PairingStatus()
    object Success : PairingStatus()
    data class Failure(val reason: String) : PairingStatus()
}

/**
 * Handles the Agent side of the Out-Of-Band SAS pairing handshake.
 */
class AgentPairingCoordinator(
    private val trustStore: TrustStore,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    suspend fun executePairing(
        socket: Socket,
        autoApproveIfPinned: Boolean = true,
        onSasGenerated: suspend (String) -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val alreadyPaired = trustStore.isPaired()
        if (alreadyPaired && !autoApproveIfPinned) {
            Log.w("PairingEngine", "Agent: Rejecting pairing request because Agent is already paired.")
            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.PAIRING_FAILURE,
                    severity = SecuritySeverity.WARNING,
                    description = "Pairing attempt rejected: Agent is already paired to a Controller"
                )
            )
            return@withContext false
        }

        socket.soTimeout = 30000 // 30-second handshake timeout
        val input = socket.getInputStream()
        val output = socket.getOutputStream()

        var agentEphemeral: KeyPairData? = null
        var sharedSecret: ByteArray? = null

        try {
            Log.d("PairingEngine", "Agent: Starting pairing handshake, waiting for PAIR_REQUEST...")
            // 1. Read PAIR_REQUEST from Controller
            val requestHeader = readHeader(input)
            Log.d("PairingEngine", "Agent: Received header category=${requestHeader.category}, type=${requestHeader.type}")
            if (requestHeader.category != FrameConstants.CATEGORY_PAIRING || requestHeader.type != FrameConstants.TYPE_PAIR_REQUEST) {
                throw SecurityException("Expected PAIR_REQUEST frame")
            }
            val requestPayload = readPayload(input, requestHeader.payloadLength)
            val pairRequest = json.decodeFromString<PairRequest>(String(requestPayload, Charsets.UTF_8))

            val controllerEphPub = Base64.decode(pairRequest.controllerEphemeralPubKey, Base64.NO_WRAP)
            val controllerIdPub = Base64.decode(pairRequest.controllerIdentityPubKey, Base64.NO_WRAP)
            val controllerNonce = Base64.decode(pairRequest.controllerNonce, Base64.NO_WRAP)

            if (controllerEphPub.size != 32 || controllerIdPub.size != 32 || controllerNonce.size != 16) {
                throw SecurityException("Invalid key or nonce lengths in PAIR_REQUEST")
            }

            val isTrustedPinnedPeer = trustStore.isPeerTrusted(controllerIdPub)
            if (alreadyPaired && !isTrustedPinnedPeer) {
                Log.w("PairingEngine", "Agent: Rejecting pairing request from unpinned Controller key.")
                return@withContext false
            }

            // 2. Generate Agent Ephemeral & Nonce
            val eph = X25519Agreement.generateKeyPair()
            agentEphemeral = eph
            val agentIdentity = trustStore.getOrCreateLocalIdentity()
            val agentNonce = ByteArray(16).apply { SecureRandom().nextBytes(this) }

            // 3. Compute Shared ECDH Secret & SAS Code
            val secret = X25519Agreement.calculateSharedSecret(eph.privateKey, controllerEphPub)
            sharedSecret = secret
            val sasCode = NoiseHandshakeEngine.computeSasCode(secret, controllerNonce, agentNonce)
            Log.d("PairingEngine", "Agent: Computed SAS code: $sasCode")

            // 4. Sign transcript with Agent Identity Key
            val transcript = NoiseHandshakeEngine.createPairingTranscript(
                ephLocal = eph.publicKey,
                ephRemote = controllerEphPub,
                nonceLocal = agentNonce,
                nonceRemote = controllerNonce
            )
            val agentSig = Ed25519Signer.sign(agentIdentity.privateKey, transcript)

            // 5. Send PAIR_RESPONSE to Controller
            val pairResponse = PairResponse(
                agentEphemeralPubKey = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP),
                agentIdentityPubKey = Base64.encodeToString(agentIdentity.publicKey, Base64.NO_WRAP),
                agentNonce = Base64.encodeToString(agentNonce, Base64.NO_WRAP),
                agentSignature = Base64.encodeToString(agentSig, Base64.NO_WRAP),
                timestampMs = System.currentTimeMillis()
            )
            sendFrame(output, FrameConstants.CATEGORY_PAIRING, FrameConstants.TYPE_PAIR_RESPONSE, json.encodeToString(pairResponse).toByteArray())
            Log.d("PairingEngine", "Agent: Sent PAIR_RESPONSE, awaiting SAS confirmation from user...")

            // 6. Auto-approve when pinned peer matches, otherwise require interactive SAS confirmation
            val userConfirmed = if (autoApproveIfPinned && isTrustedPinnedPeer) {
                Log.i("PairingEngine", "Agent: Auto-approving already-pinned Controller identity (skipping SAS).")
                true
            } else {
                onSasGenerated(sasCode)
            }
            Log.d("PairingEngine", "Agent: User SAS confirmation result = $userConfirmed")
            if (!userConfirmed) {
                SecurityAuditLogger.log(
                    SecurityEvent(
                        eventType = SecurityEventType.PAIRING_FAILURE,
                        severity = SecuritySeverity.WARNING,
                        description = "User rejected SAS verification on Agent"
                    )
                )
                return@withContext false
            }

            // 7. Read PAIR_CONFIRM from Controller
            Log.d("PairingEngine", "Agent: Reading PAIR_CONFIRM from Controller...")
            val confirmHeader = readHeader(input)
            val confirmPayload = readPayload(input, confirmHeader.payloadLength)
            val pairConfirm = json.decodeFromString<PairConfirm>(String(confirmPayload, Charsets.UTF_8))
            val controllerSig = Base64.decode(pairConfirm.controllerSignature, Base64.NO_WRAP)

            if (controllerSig.size != 64) {
                throw SecurityException("Invalid controller signature length")
            }

            // 8. Verify Controller Signature
            val controllerTranscript = NoiseHandshakeEngine.createPairingTranscript(
                ephLocal = controllerEphPub,
                ephRemote = eph.publicKey,
                nonceLocal = controllerNonce,
                nonceRemote = agentNonce
            )
            val isValid = Ed25519Signer.verify(controllerIdPub, controllerTranscript, controllerSig)
            Log.d("PairingEngine", "Agent: Controller signature verified = $isValid")
            if (!isValid) {
                throw SecurityException("Controller pairing signature verification failed")
            }

            // 9. Pin Controller Public Key to Secure Storage
            trustStore.pinPeer(controllerIdPub, "PairedController")
            Log.d("PairingEngine", "Agent: Pinned Controller identity key.")
            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.PAIRING_SUCCESS,
                    severity = SecuritySeverity.INFO,
                    description = "Agent successfully paired with Controller",
                    peerFingerprint = Base64.encodeToString(controllerIdPub.take(8).toByteArray(), Base64.NO_WRAP)
                )
            )

            // 10. Send PAIR_COMPLETE
            val complete = PairComplete(success = true, message = "Pairing successful")
            sendFrame(output, FrameConstants.CATEGORY_PAIRING, FrameConstants.TYPE_PAIR_COMPLETE, json.encodeToString(complete).toByteArray())
            Log.d("PairingEngine", "Agent: Sent PAIR_COMPLETE. Pairing finished successfully!")
            true
        } catch (e: Exception) {
            Log.e("PairingEngine", "Agent: Pairing failed with exception: ${e.message}", e)
            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.PAIRING_FAILURE,
                    severity = SecuritySeverity.CRITICAL,
                    description = "Pairing failed: ${e.message}"
                )
            )
            false
        } finally {
            agentEphemeral?.destroy()
            sharedSecret?.fill(0)
        }
    }

    private fun readHeader(input: InputStream): ProtocolHeader {
        val headerBytes = ByteArray(FrameConstants.HEADER_SIZE_BYTES)
        var read = 0
        while (read < headerBytes.size) {
            val count = input.read(headerBytes, read, headerBytes.size - read)
            if (count == -1) throw java.io.EOFException("Stream ended while reading header")
            read += count
        }
        return ProtocolHeader.deserialize(headerBytes)
    }

    private fun readPayload(input: InputStream, length: Int): ByteArray {
        val payload = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(payload, read, length - read)
            if (count == -1) throw java.io.EOFException("Stream ended while reading payload")
            read += count
        }
        return payload
    }

    private fun sendFrame(output: OutputStream, category: Byte, type: Byte, payload: ByteArray) {
        val header = ProtocolHeader(
            category = category,
            type = type,
            flags = FrameConstants.FLAG_HANDSHAKE,
            sequenceNumber = 0L,
            payloadLength = payload.size
        )
        val frame = ProtocolFrame(header, payload)
        output.write(frame.toByteArray())
        output.flush()
    }
}

/**
 * Handles the Controller side of the Out-Of-Band SAS pairing handshake.
 */
class ControllerPairingCoordinator(
    private val trustStore: TrustStore,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    suspend fun executePairing(
        socket: Socket,
        autoApproveIfPinned: Boolean = true,
        onSasGenerated: suspend (String) -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val alreadyPaired = trustStore.isPaired()
        if (alreadyPaired && !autoApproveIfPinned) {
            Log.w("PairingEngine", "Controller: Rejecting pairing attempt because Controller is already paired.")
            return@withContext false
        }

        socket.soTimeout = 30000 // 30-second handshake timeout
        val input = socket.getInputStream()
        val output = socket.getOutputStream()

        var controllerEphemeral: KeyPairData? = null
        var sharedSecret: ByteArray? = null

        try {
            Log.d("PairingEngine", "Controller: Starting pairing handshake, generating ephemeral keys...")
            val eph = X25519Agreement.generateKeyPair()
            controllerEphemeral = eph
            val controllerIdentity = trustStore.getOrCreateLocalIdentity()
            val controllerNonce = ByteArray(16).apply { SecureRandom().nextBytes(this) }

            // 1. Send PAIR_REQUEST to Agent
            val pairRequest = PairRequest(
                controllerEphemeralPubKey = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP),
                controllerIdentityPubKey = Base64.encodeToString(controllerIdentity.publicKey, Base64.NO_WRAP),
                controllerNonce = Base64.encodeToString(controllerNonce, Base64.NO_WRAP),
                timestampMs = System.currentTimeMillis()
            )
            sendFrame(output, FrameConstants.CATEGORY_PAIRING, FrameConstants.TYPE_PAIR_REQUEST, json.encodeToString(pairRequest).toByteArray())
            Log.d("PairingEngine", "Controller: Sent PAIR_REQUEST, reading PAIR_RESPONSE...")

            // 2. Read PAIR_RESPONSE from Agent
            val responseHeader = readHeader(input)
            val responsePayload = readPayload(input, responseHeader.payloadLength)
            val pairResponse = json.decodeFromString<PairResponse>(String(responsePayload, Charsets.UTF_8))

            val agentEphPub = Base64.decode(pairResponse.agentEphemeralPubKey, Base64.NO_WRAP)
            val agentIdPub = Base64.decode(pairResponse.agentIdentityPubKey, Base64.NO_WRAP)
            val agentNonce = Base64.decode(pairResponse.agentNonce, Base64.NO_WRAP)
            val agentSig = Base64.decode(pairResponse.agentSignature, Base64.NO_WRAP)

            if (agentEphPub.size != 32 || agentIdPub.size != 32 || agentNonce.size != 16 || agentSig.size != 64) {
                throw SecurityException("Invalid key, nonce, or signature lengths in PAIR_RESPONSE")
            }

            // 3. Verify Agent Signature
            val agentTranscript = NoiseHandshakeEngine.createPairingTranscript(
                ephLocal = agentEphPub,
                ephRemote = eph.publicKey,
                nonceLocal = agentNonce,
                nonceRemote = controllerNonce
            )
            val isAgentSigValid = Ed25519Signer.verify(agentIdPub, agentTranscript, agentSig)
            Log.d("PairingEngine", "Controller: Agent signature verified = $isAgentSigValid")
            if (!isAgentSigValid) {
                throw SecurityException("Agent signature verification failed")
            }

            val isTrustedPinnedPeer = trustStore.isPeerTrusted(agentIdPub)
            if (alreadyPaired && !isTrustedPinnedPeer) {
                Log.w("PairingEngine", "Controller: Rejecting pairing because Agent key does not match pinned peer.")
                return@withContext false
            }

            // 4. Compute Shared ECDH Secret & SAS Code
            val secret = X25519Agreement.calculateSharedSecret(eph.privateKey, agentEphPub)
            sharedSecret = secret
            val sasCode = NoiseHandshakeEngine.computeSasCode(secret, controllerNonce, agentNonce)
            Log.d("PairingEngine", "Controller: Computed SAS code: $sasCode")

            // 5. Auto-confirm if pinned Ed25519 peer matched, otherwise prompt user for SAS confirmation
            val userConfirmed = if (autoApproveIfPinned && isTrustedPinnedPeer) {
                Log.i("PairingEngine", "Controller: Auto-approving already-pinned Agent identity (skipping SAS).")
                true
            } else {
                onSasGenerated(sasCode)
            }
            Log.d("PairingEngine", "Controller: User SAS confirmation result = $userConfirmed")
            if (!userConfirmed) {
                return@withContext false
            }

            // 6. Sign Controller Transcript
            val controllerTranscript = NoiseHandshakeEngine.createPairingTranscript(
                ephLocal = eph.publicKey,
                ephRemote = agentEphPub,
                nonceLocal = controllerNonce,
                nonceRemote = agentNonce
            )
            val controllerSig = Ed25519Signer.sign(controllerIdentity.privateKey, controllerTranscript)

            // 7. Send PAIR_CONFIRM
            val pairConfirm = PairConfirm(
                controllerSignature = Base64.encodeToString(controllerSig, Base64.NO_WRAP)
            )
            sendFrame(output, FrameConstants.CATEGORY_PAIRING, FrameConstants.TYPE_PAIR_CONFIRM, json.encodeToString(pairConfirm).toByteArray())
            Log.d("PairingEngine", "Controller: Sent PAIR_CONFIRM, reading PAIR_COMPLETE...")

            // 8. Read PAIR_COMPLETE
            val completeHeader = readHeader(input)
            val completePayload = readPayload(input, completeHeader.payloadLength)
            val pairComplete = json.decodeFromString<PairComplete>(String(completePayload, Charsets.UTF_8))
            Log.d("PairingEngine", "Controller: Received PAIR_COMPLETE success=${pairComplete.success}")

            if (pairComplete.success) {
                trustStore.pinPeer(agentIdPub, "PairedAgent")
                Log.d("PairingEngine", "Controller: Pinned Agent identity key. Pairing finished successfully!")
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.e("PairingEngine", "Controller: Pairing failed with exception: ${e.message}", e)
            false
        } finally {
            controllerEphemeral?.destroy()
            sharedSecret?.fill(0)
        }
    }

    private fun readHeader(input: InputStream): ProtocolHeader {
        val headerBytes = ByteArray(FrameConstants.HEADER_SIZE_BYTES)
        var read = 0
        while (read < headerBytes.size) {
            val count = input.read(headerBytes, read, headerBytes.size - read)
            if (count == -1) throw java.io.EOFException("Stream ended while reading header")
            read += count
        }
        return ProtocolHeader.deserialize(headerBytes)
    }

    private fun readPayload(input: InputStream, length: Int): ByteArray {
        val payload = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(payload, read, length - read)
            if (count == -1) throw java.io.EOFException("Stream ended while reading payload")
            read += count
        }
        return payload
    }

    private fun sendFrame(output: OutputStream, category: Byte, type: Byte, payload: ByteArray) {
        val header = ProtocolHeader(
            category = category,
            type = type,
            flags = FrameConstants.FLAG_HANDSHAKE,
            sequenceNumber = 0L,
            payloadLength = payload.size
        )
        val frame = ProtocolFrame(header, payload)
        output.write(frame.toByteArray())
        output.flush()
    }
}
