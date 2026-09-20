package com.personal.rc.network.session

import android.util.Base64
import com.personal.rc.crypto.ec.X25519Agreement
import com.personal.rc.crypto.noise.NoiseCipherState
import com.personal.rc.crypto.noise.NoiseHandshakeEngine
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.frame.ProtocolFrameCodec
import com.personal.rc.protocol.frame.ProtocolHeader
import com.personal.rc.protocol.model.AuthHandshake
import com.personal.rc.protocol.model.HeartbeatPing
import com.personal.rc.protocol.model.HeartbeatPong
import com.personal.rc.protocol.model.ProtocolMessage
import com.personal.rc.storage.TrustStore
import com.personal.rc.storage.audit.SecurityAuditLogger
import com.personal.rc.storage.audit.SecurityEvent
import com.personal.rc.storage.audit.SecurityEventType
import com.personal.rc.storage.audit.SecuritySeverity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.Socket

/**
 * Manages an active end-to-end encrypted session using Noise_IKpsk2.
 */
class AuthenticatedSessionManager(
    private val socket: Socket,
    private val trustStore: TrustStore,
    private val codec: ProtocolFrameCodec = ProtocolFrameCodec(),
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private var txCipherState: NoiseCipherState? = null
    private var rxCipherState: NoiseCipherState? = null
    private var isClosed = false

    /**
     * Executes Controller session initiation (handshake).
     */
    suspend fun initiateControllerSession(): Boolean = withContext(Dispatchers.IO) {
        val pinnedAgentKey = trustStore.getPinnedPeerPublicKey()
            ?: throw SecurityException("Agent is not paired")

        val localIdentity = trustStore.getLocalIdentity()
            ?: throw SecurityException("Local identity key missing")

        val localEphemeral = X25519Agreement.generateKeyPair()

        // 1. Send AUTH_HANDSHAKE
        val handshakeMsg = AuthHandshake(
            ephemeralPubKey = Base64.encodeToString(localEphemeral.publicKey, Base64.NO_WRAP),
            staticEncrypted = "",
            timestampMs = System.currentTimeMillis()
        )
        val out = socket.getOutputStream()
        val inp = socket.getInputStream()

        // Write handshake frame
        codec.writeEncryptedFrame(
            outputStream = out,
            category = FrameConstants.CATEGORY_AUTH,
            type = FrameConstants.TYPE_AUTH_HANDSHAKE,
            streamId = 0,
            cipherState = NoiseCipherState(ByteArray(32)), // Temporary handshake state
            plaintextPayload = json.encodeToString(handshakeMsg).toByteArray(Charsets.UTF_8)
        )

        // 2. Read Agent Response
        val (header, payload) = codec.readDecryptedFrame(
            inputStream = inp,
            cipherState = NoiseCipherState(ByteArray(32))
        )
        val agentHandshake = json.decodeFromString<AuthHandshake>(String(payload, Charsets.UTF_8))
        val agentEphPub = Base64.decode(agentHandshake.ephemeralPubKey, Base64.NO_WRAP)

        // 3. Complete Noise_IKpsk2 Key Agreement
        val handshakeResult = NoiseHandshakeEngine.initiateSessionHandshake(
            initiatorStatic = localIdentity,
            initiatorEphemeral = localEphemeral,
            responderStaticPubKey = pinnedAgentKey,
            responderEphemeralPubKey = agentEphPub
        )

        txCipherState = NoiseCipherState(handshakeResult.txKey)
        rxCipherState = NoiseCipherState(handshakeResult.rxKey)
        handshakeResult.destroy()

        SecurityAuditLogger.log(
            SecurityEvent(
                eventType = SecurityEventType.AUTHENTICATION_SUCCESS,
                severity = SecuritySeverity.INFO,
                description = "Controller established secure session with Agent"
            )
        )
        true
    }

    /**
     * Executes Agent session response (handshake).
     */
    suspend fun respondAgentSession(): Boolean = withContext(Dispatchers.IO) {
        val pinnedControllerKey = trustStore.getPinnedPeerPublicKey()
            ?: throw SecurityException("Controller is not paired")

        val localIdentity = trustStore.getLocalIdentity()
            ?: throw SecurityException("Local identity key missing")

        val localEphemeral = X25519Agreement.generateKeyPair()
        val inp = socket.getInputStream()
        val out = socket.getOutputStream()

        // 1. Read Controller Handshake
        val (header, payload) = codec.readDecryptedFrame(
            inputStream = inp,
            cipherState = NoiseCipherState(ByteArray(32))
        )
        val controllerHandshake = json.decodeFromString<AuthHandshake>(String(payload, Charsets.UTF_8))
        val controllerEphPub = Base64.decode(controllerHandshake.ephemeralPubKey, Base64.NO_WRAP)

        // 2. Complete Noise_IKpsk2 Key Agreement
        val handshakeResult = NoiseHandshakeEngine.respondSessionHandshake(
            responderStatic = localIdentity,
            responderEphemeral = localEphemeral,
            initiatorStaticPubKey = pinnedControllerKey,
            initiatorEphemeralPubKey = controllerEphPub
        )

        // 3. Send Agent Handshake Response
        val responseHandshake = AuthHandshake(
            ephemeralPubKey = Base64.encodeToString(localEphemeral.publicKey, Base64.NO_WRAP),
            staticEncrypted = "",
            timestampMs = System.currentTimeMillis()
        )
        codec.writeEncryptedFrame(
            outputStream = out,
            category = FrameConstants.CATEGORY_AUTH,
            type = FrameConstants.TYPE_AUTH_HANDSHAKE,
            streamId = 0,
            cipherState = NoiseCipherState(ByteArray(32)),
            plaintextPayload = json.encodeToString(responseHandshake).toByteArray(Charsets.UTF_8)
        )

        txCipherState = NoiseCipherState(handshakeResult.txKey)
        rxCipherState = NoiseCipherState(handshakeResult.rxKey)
        handshakeResult.destroy()

        SecurityAuditLogger.log(
            SecurityEvent(
                eventType = SecurityEventType.AUTHENTICATION_SUCCESS,
                severity = SecuritySeverity.INFO,
                description = "Agent accepted and established secure session with Controller"
            )
        )
        true
    }

    suspend fun sendMessage(category: Byte, type: Byte, message: ProtocolMessage) = withContext(Dispatchers.IO) {
        val tx = txCipherState ?: throw IllegalStateException("Session not established")
        val jsonPayload = json.encodeToString(message).toByteArray(Charsets.UTF_8)
        codec.writeEncryptedFrame(
            outputStream = socket.getOutputStream(),
            category = category,
            type = type,
            streamId = 0,
            cipherState = tx,
            plaintextPayload = jsonPayload
        )
    }

    suspend fun readMessage(): Pair<ProtocolHeader, ByteArray> = withContext(Dispatchers.IO) {
        val rx = rxCipherState ?: throw IllegalStateException("Session not established")
        codec.readDecryptedFrame(socket.getInputStream(), rx)
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        txCipherState?.destroy()
        rxCipherState?.destroy()
        try { socket.close() } catch (_: Exception) {}
    }
}
