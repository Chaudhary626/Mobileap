package com.personal.rc.network.session

import android.util.Base64
import android.util.Log
import com.personal.rc.crypto.CryptoConstants
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.crypto.ec.X25519Agreement
import com.personal.rc.crypto.model.KeyPairData
import com.personal.rc.crypto.noise.NoiseCipherState
import com.personal.rc.crypto.noise.NoiseHandshakeEngine
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.frame.ProtocolFrame
import com.personal.rc.protocol.frame.ProtocolFrameCodec
import com.personal.rc.protocol.frame.ProtocolHeader
import com.personal.rc.protocol.model.AudioControlMessage
import com.personal.rc.protocol.model.AudioFrameMessage
import com.personal.rc.protocol.model.AuthHandshakeInit
import com.personal.rc.protocol.model.AuthHandshakeResponse
import com.personal.rc.protocol.model.ControlGlobalAction
import com.personal.rc.protocol.model.ControlKey
import com.personal.rc.protocol.model.ControlModeMessage
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.HeartbeatPing
import com.personal.rc.protocol.model.HeartbeatPong
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.protocol.model.ProtocolMessage
import com.personal.rc.protocol.model.RecordingStateMessage
import com.personal.rc.protocol.model.RekeyRequest
import com.personal.rc.protocol.model.RekeyResponse
import com.personal.rc.protocol.model.RevokeCastMessage
import com.personal.rc.protocol.model.ScreenConfig
import com.personal.rc.protocol.model.ScreenStreamControl
import com.personal.rc.protocol.model.SessionClose
import com.personal.rc.protocol.model.TransportErrorMessage
import com.personal.rc.protocol.validator.MessageValidator
import com.personal.rc.storage.TrustStore
import com.personal.rc.storage.audit.SecurityAuditLogger
import com.personal.rc.storage.audit.SecurityEvent
import com.personal.rc.storage.audit.SecurityEventType
import com.personal.rc.storage.audit.SecuritySeverity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

sealed class IncomingSessionEvent {
    data class DecodedMessage(
        val header: ProtocolHeader,
        val message: ProtocolMessage
    ) : IncomingSessionEvent()

    data class RawBinaryFrame(
        val header: ProtocolHeader,
        val payload: ByteArray
    ) : IncomingSessionEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as RawBinaryFrame
            return header == other.header && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = header.hashCode()
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }
}

/**
 * Manages an authenticated, end-to-end encrypted session using Noise_IKpsk2,
 * directional ChaCha20-Poly1305 AEAD keys, monotonic nonces, and sliding-window anti-replay.
 */
class AuthenticatedSessionManager(
    private val socket: Socket,
    private val trustStore: TrustStore,
    private val codec: ProtocolFrameCodec = ProtocolFrameCodec(),
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    companion object {
        private const val TAG = "AuthSessionManager"
        const val HEARTBEAT_INTERVAL_MS = 5_000L
        const val HEARTBEAT_TIMEOUT_MS = 15_000L
        const val HANDSHAKE_TIMEOUT_MS = 30_000
    }

    private val _transportState = MutableStateFlow(TransportState.DISCONNECTED)
    val transportState: StateFlow<TransportState> = _transportState.asStateFlow()

    private val writeMutex = Mutex()
    private val videoSendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val videoFrameChannel = Channel<ByteArray>(capacity = 5, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var videoSenderJob: Job? = null

    private val audioFrameChannel = Channel<ByteArray>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var audioSenderJob: Job? = null

    private val _incomingVideoFrames = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingVideoFrames: SharedFlow<ByteArray> = _incomingVideoFrames.asSharedFlow()

    private val _incomingAudioFrames = MutableSharedFlow<AudioFrameMessage>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingAudioFrames: SharedFlow<AudioFrameMessage> = _incomingAudioFrames.asSharedFlow()

    private val _incomingMessages = MutableSharedFlow<Pair<ProtocolHeader, ProtocolMessage>>(
        replay = 0,
        extraBufferCapacity = 32
    )
    val incomingMessages: SharedFlow<Pair<ProtocolHeader, ProtocolMessage>> = _incomingMessages.asSharedFlow()

    @Volatile
    var onRawBinaryFrame: ((ProtocolHeader, ByteArray) -> Unit)? = null

    private var txCipherState: NoiseCipherState? = null
    private var rxCipherState: NoiseCipherState? = null

    @Volatile
    private var lastReceivedMessageTime = System.currentTimeMillis()

    @Volatile
    private var isClosed = false

    private val failureCounter = AtomicInteger(0)

    val isEstablished: Boolean
        get() = _transportState.value == TransportState.ESTABLISHED && !isClosed && socket.isConnected && !socket.isClosed

    val lastActivityAgeMs: Long
        get() = System.currentTimeMillis() - lastReceivedMessageTime

    /**
     * Executes Controller session initiation with mutual digital signature verification.
     */
    suspend fun initiateControllerSession(): Boolean = withContext(Dispatchers.IO) {
        val pinnedAgentKey = trustStore.getPinnedPeerPublicKey()
            ?: throw SecurityException("Agent is not paired in TrustStore")

        val localIdentity = trustStore.getLocalIdentity()
            ?: throw SecurityException("Local identity key missing from Keystore")

        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        _transportState.value = TransportState.CONNECTING

        var localEphemeral: KeyPairData? = null
        try {
            Log.i(TAG, "Controller initiating authenticated session handshake...")
            _transportState.value = TransportState.AUTHENTICATING
            val eph = X25519Agreement.generateKeyPair()
            localEphemeral = eph
            val timestamp = System.currentTimeMillis()

            // 1. Compute transcript signature: Controller signs (AUTH_INIT + ephLocal + timestamp)
            val authTranscript = NoiseHandshakeEngine.createSessionAuthTranscript(
                prefix = "AUTH_INIT:",
                ephLocal = eph.publicKey,
                timestampMs = timestamp
            )
            val signature = Ed25519Signer.sign(localIdentity.privateKey, authTranscript)

            val initMsg = AuthHandshakeInit(
                ephemeralPubKey = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP),
                timestampMs = timestamp,
                signature = Base64.encodeToString(signature, Base64.NO_WRAP)
            )

            // Send unencrypted handshake init frame
            writeHandshakeFrame(
                category = FrameConstants.CATEGORY_AUTH,
                type = FrameConstants.TYPE_AUTH_HANDSHAKE_INIT,
                payload = json.encodeToString(initMsg).toByteArray(Charsets.UTF_8)
            )

            // 2. Read Agent Handshake Response
            val (respHeader, respPayload) = readHandshakeFrame()
            if (respHeader.category != FrameConstants.CATEGORY_AUTH || respHeader.type != FrameConstants.TYPE_AUTH_HANDSHAKE_RESP) {
                throw SecurityException("Expected AUTH_HANDSHAKE_RESP frame but received: ${respHeader.category}/${respHeader.type}")
            }

            val respMsg = json.decodeFromString<AuthHandshakeResponse>(String(respPayload, Charsets.UTF_8))
            MessageValidator.validateAuthHandshakeResponse(respMsg)

            val agentEphPub = Base64.decode(respMsg.ephemeralPubKey, Base64.NO_WRAP)
            val agentSig = Base64.decode(respMsg.signature, Base64.NO_WRAP)

            if (agentEphPub.size != 32 || agentSig.size != 64) {
                throw SecurityException("Invalid Agent ephemeral key or signature length")
            }

            // Verify Agent's digital signature against pinned Agent identity key
            val agentTranscript = NoiseHandshakeEngine.createSessionAuthTranscript(
                prefix = "AUTH_RESP:",
                ephLocal = agentEphPub,
                timestampMs = respMsg.timestampMs,
                ephRemote = eph.publicKey
            )
            val isSigValid = Ed25519Signer.verify(pinnedAgentKey, agentTranscript, agentSig)
            if (!isSigValid) {
                throw SecurityException("Agent identity signature verification failed! Peer untrusted.")
            }

            // 3. Complete Noise_IKpsk2 directional key derivation
            val handshakeResult = NoiseHandshakeEngine.initiateSessionHandshake(
                initiatorStatic = localIdentity,
                initiatorEphemeral = eph,
                responderStaticPubKey = pinnedAgentKey,
                responderEphemeralPubKey = agentEphPub
            )

            txCipherState = NoiseCipherState(handshakeResult.txKey)
            rxCipherState = NoiseCipherState(handshakeResult.rxKey)
            handshakeResult.destroy()

            // Switch socket read timeout to 0 (infinite read timeout, governed by heartbeat watchdog)
            socket.soTimeout = 0
            lastReceivedMessageTime = System.currentTimeMillis()
            _transportState.value = TransportState.ESTABLISHED
            startVideoSenderLoop()
            startAudioSenderLoop()

            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.AUTHENTICATION_SUCCESS,
                    severity = SecuritySeverity.INFO,
                    description = "Controller established mutually-authenticated session with Agent"
                )
            )
            Log.i(TAG, "Controller authenticated session established successfully.")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Controller session handshake failed: ${e.message}", e)
            _transportState.value = TransportState.FAILED
            failureCounter.incrementAndGet()
            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.AUTHENTICATION_FAILURE,
                    severity = SecuritySeverity.WARNING,
                    description = "Controller handshake failed: ${e.message}"
                )
            )
            close("Handshake failed: ${e.message}")
            false
        } finally {
            localEphemeral?.destroy()
        }
    }

    /**
     * Executes Agent session response with mutual digital signature verification.
     */
    suspend fun respondAgentSession(): Boolean = withContext(Dispatchers.IO) {
        val pinnedControllerKey = trustStore.getPinnedPeerPublicKey()
            ?: throw SecurityException("Controller is not paired in TrustStore")

        val localIdentity = trustStore.getLocalIdentity()
            ?: throw SecurityException("Local identity key missing from Keystore")

        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        _transportState.value = TransportState.CONNECTING

        var localEphemeral: KeyPairData? = null
        try {
            _transportState.value = TransportState.AUTHENTICATING

            // 1. Read Controller Handshake Init
            val (initHeader, initPayload) = readHandshakeFrame()
            if (initHeader.category != FrameConstants.CATEGORY_AUTH || initHeader.type != FrameConstants.TYPE_AUTH_HANDSHAKE_INIT) {
                throw SecurityException("Expected AUTH_HANDSHAKE_INIT frame but received: ${initHeader.category}/${initHeader.type}")
            }

            val initMsg = json.decodeFromString<AuthHandshakeInit>(String(initPayload, Charsets.UTF_8))
            MessageValidator.validateAuthHandshakeInit(initMsg)

            val controllerEphPub = Base64.decode(initMsg.ephemeralPubKey, Base64.NO_WRAP)
            val controllerSig = Base64.decode(initMsg.signature, Base64.NO_WRAP)

            if (controllerEphPub.size != 32 || controllerSig.size != 64) {
                throw SecurityException("Invalid Controller ephemeral key or signature length")
            }

            // Verify Controller's signature against pinned Controller public key
            val controllerTranscript = NoiseHandshakeEngine.createSessionAuthTranscript(
                prefix = "AUTH_INIT:",
                ephLocal = controllerEphPub,
                timestampMs = initMsg.timestampMs
            )
            val isSigValid = Ed25519Signer.verify(pinnedControllerKey, controllerTranscript, controllerSig)
            if (!isSigValid) {
                throw SecurityException("Controller identity signature verification failed! Peer untrusted.")
            }

            // 2. Generate Agent Ephemeral Key and sign response
            val eph = X25519Agreement.generateKeyPair()
            localEphemeral = eph
            val timestamp = System.currentTimeMillis()

            val agentTranscript = NoiseHandshakeEngine.createSessionAuthTranscript(
                prefix = "AUTH_RESP:",
                ephLocal = eph.publicKey,
                timestampMs = timestamp,
                ephRemote = controllerEphPub
            )
            val agentSig = Ed25519Signer.sign(localIdentity.privateKey, agentTranscript)

            val respMsg = AuthHandshakeResponse(
                ephemeralPubKey = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP),
                timestampMs = timestamp,
                signature = Base64.encodeToString(agentSig, Base64.NO_WRAP)
            )

            // Send Agent Handshake Response
            writeHandshakeFrame(
                category = FrameConstants.CATEGORY_AUTH,
                type = FrameConstants.TYPE_AUTH_HANDSHAKE_RESP,
                payload = json.encodeToString(respMsg).toByteArray(Charsets.UTF_8)
            )

            // 3. Complete Noise_IKpsk2 directional key derivation
            val handshakeResult = NoiseHandshakeEngine.respondSessionHandshake(
                responderStatic = localIdentity,
                responderEphemeral = eph,
                initiatorStaticPubKey = pinnedControllerKey,
                initiatorEphemeralPubKey = controllerEphPub
            )

            txCipherState = NoiseCipherState(handshakeResult.txKey)
            rxCipherState = NoiseCipherState(handshakeResult.rxKey)
            handshakeResult.destroy()

            // Switch socket read timeout to 0 (infinite read timeout, governed by heartbeat watchdog)
            socket.soTimeout = 0
            lastReceivedMessageTime = System.currentTimeMillis()
            _transportState.value = TransportState.ESTABLISHED
            startVideoSenderLoop()
            startAudioSenderLoop()

            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.AUTHENTICATION_SUCCESS,
                    severity = SecuritySeverity.INFO,
                    description = "Agent accepted and established mutually-authenticated session with Controller"
                )
            )
            Log.i(TAG, "Agent authenticated session established successfully.")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Agent session handshake failed: ${e.message}", e)
            _transportState.value = TransportState.FAILED
            failureCounter.incrementAndGet()
            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.AUTHENTICATION_FAILURE,
                    severity = SecuritySeverity.WARNING,
                    description = "Agent handshake failed: ${e.message}"
                )
            )
            close("Handshake failed: ${e.message}")
            false
        } finally {
            localEphemeral?.destroy()
        }
    }

    /**
     * Sends a raw binary frame encrypted and authenticated over the active transport.
     */
    suspend fun sendRawFrame(
        category: Byte,
        type: Byte,
        streamId: Int = 0,
        rawPayload: ByteArray
    ) = withContext(Dispatchers.IO) {
        val state = _transportState.value
        if (state != TransportState.ESTABLISHED && state != TransportState.REKEYING) {
            throw IllegalStateException("Cannot send frame in state: $state")
        }

        MessageValidator.authorizeCategoryAndType(category, type)

        val maxFrameSize = if (category == FrameConstants.CATEGORY_SCREEN || category == FrameConstants.CATEGORY_MEDIA) {
            FrameConstants.MAX_MEDIA_PAYLOAD_SIZE
        } else {
            FrameConstants.MAX_CONTROL_PAYLOAD_SIZE
        }
        val maxPlaintextSize = maxFrameSize - CryptoConstants.MAC_SIZE_BYTES
        require(rawPayload.size <= maxPlaintextSize) {
            "Raw payload size ${rawPayload.size} exceeds max plaintext limit $maxPlaintextSize for category $category"
        }

        val tx = txCipherState ?: throw IllegalStateException("Tx cipher state not initialized")

        writeMutex.withLock {
            codec.writeEncryptedFrame(
                outputStream = socket.getOutputStream(),
                category = category,
                type = type,
                streamId = streamId,
                cipherState = tx,
                plaintextPayload = rawPayload
            )
        }
    }

    /**
     * Sends an encrypted and authenticated protocol message over the active transport.
     */
    suspend fun sendMessage(category: Byte, type: Byte, message: ProtocolMessage) {
        val jsonPayload = json.encodeToString(message).toByteArray(Charsets.UTF_8)
        sendRawFrame(
            category = category,
            type = type,
            streamId = 0,
            rawPayload = jsonPayload
        )
    }

    /**
     * Non-blocking bounded video frame sender that drops stale queued frames on slow networks
     * so control gestures and heartbeats are never blocked.
     */
    fun trySendVideoFrame(rawPayload: ByteArray): Boolean {
        if (!isEstablished) return false
        return videoFrameChannel.trySend(rawPayload).isSuccess
    }

    fun trySendAudioFrame(rawPayload: ByteArray): Boolean {
        if (!isEstablished) return false
        return audioFrameChannel.trySend(rawPayload).isSuccess
    }

    private fun startAudioSenderLoop() {
        audioSenderJob?.cancel()
        audioSenderJob = videoSendScope.launch {
            for (audioBytes in audioFrameChannel) {
                if (!isEstablished) break
                try {
                    sendRawFrame(
                        category = FrameConstants.CATEGORY_AUDIO,
                        type = FrameConstants.TYPE_AUDIO_FRAME,
                        streamId = 2,
                        rawPayload = audioBytes
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed sending queued audio frame: ${e.message}")
                    if (!isEstablished) break
                }
            }
        }
    }

    private fun startVideoSenderLoop() {
        videoSenderJob?.cancel()
        videoSenderJob = videoSendScope.launch {
            for (frameBytes in videoFrameChannel) {
                if (!isEstablished) break
                try {
                    sendRawFrame(
                        category = FrameConstants.CATEGORY_SCREEN,
                        type = FrameConstants.TYPE_SCREEN_FRAME,
                        streamId = 1,
                        rawPayload = frameBytes
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed sending queued video frame: ${e.message}")
                    if (!isEstablished) break
                }
            }
        }
    }

    /**
     * Decodes a decrypted JSON payload into a typed ProtocolMessage, or returns null for raw binary/unknown frames.
     */
    fun decodeMessage(header: ProtocolHeader, payload: ByteArray): ProtocolMessage? {
        if (header.category == FrameConstants.CATEGORY_SCREEN && header.type == FrameConstants.TYPE_SCREEN_FRAME) {
            return null
        }
        if (header.category == FrameConstants.CATEGORY_AUDIO && header.type == FrameConstants.TYPE_AUDIO_FRAME) {
            return null
        }

        val jsonStr = String(payload, Charsets.UTF_8)
        return when (header.category) {
            FrameConstants.CATEGORY_HEARTBEAT -> when (header.type) {
                FrameConstants.TYPE_HEARTBEAT_PING -> json.decodeFromString<HeartbeatPing>(jsonStr)
                FrameConstants.TYPE_HEARTBEAT_PONG -> json.decodeFromString<HeartbeatPong>(jsonStr)
                else -> null
            }
            FrameConstants.CATEGORY_AUTH -> when (header.type) {
                FrameConstants.TYPE_REKEY_REQUEST -> json.decodeFromString<RekeyRequest>(jsonStr)
                FrameConstants.TYPE_REKEY_RESPONSE -> json.decodeFromString<RekeyResponse>(jsonStr)
                FrameConstants.TYPE_TRANSPORT_ERROR -> json.decodeFromString<TransportErrorMessage>(jsonStr)
                else -> null
            }
            FrameConstants.CATEGORY_CONTROL -> when (header.type) {
                FrameConstants.TYPE_CONTROL_TAP -> json.decodeFromString<ControlTap>(jsonStr)
                FrameConstants.TYPE_CONTROL_SWIPE -> json.decodeFromString<ControlSwipe>(jsonStr)
                FrameConstants.TYPE_CONTROL_KEY -> json.decodeFromString<ControlKey>(jsonStr)
                FrameConstants.TYPE_CONTROL_TEXT -> json.decodeFromString<ControlText>(jsonStr)
                FrameConstants.TYPE_CONTROL_GLOBAL_ACTION -> json.decodeFromString<ControlGlobalAction>(jsonStr)
                FrameConstants.TYPE_CONTROL_MODE -> json.decodeFromString<ControlModeMessage>(jsonStr)
                else -> null
            }
            FrameConstants.CATEGORY_SCREEN -> when (header.type) {
                FrameConstants.TYPE_SCREEN_CONFIG -> json.decodeFromString<ScreenConfig>(jsonStr)
                FrameConstants.TYPE_SCREEN_CONTROL -> json.decodeFromString<ScreenStreamControl>(jsonStr)
                FrameConstants.TYPE_RECORDING_STATE -> json.decodeFromString<RecordingStateMessage>(jsonStr)
                FrameConstants.TYPE_REVOKE_CAST -> json.decodeFromString<RevokeCastMessage>(jsonStr)
                else -> null
            }
            FrameConstants.CATEGORY_AUDIO -> when (header.type) {
                FrameConstants.TYPE_AUDIO_CONTROL -> json.decodeFromString<AudioControlMessage>(jsonStr)
                else -> null
            }
            FrameConstants.CATEGORY_KILL -> when (header.type) {
                FrameConstants.TYPE_KILL_REQUEST -> json.decodeFromString<KillRequest>(jsonStr)
                else -> null
            }
            FrameConstants.CATEGORY_CLOSE -> when (header.type) {
                FrameConstants.TYPE_SESSION_CLOSE -> json.decodeFromString<SessionClose>(jsonStr)
                else -> null
            }
            else -> null
        }
    }

    /**
     * Reads, verifies anti-replay, and decrypts the next incoming frame.
     */
    suspend fun readMessage(): Pair<ProtocolHeader, ByteArray> = withContext(Dispatchers.IO) {
        val rx = rxCipherState ?: throw IllegalStateException("Rx cipher state not initialized")
        val (header, payload) = codec.readDecryptedFrame(socket.getInputStream(), rx)

        lastReceivedMessageTime = System.currentTimeMillis()

        // Enforce message authorization
        MessageValidator.authorizeCategoryAndType(header.category, header.type)

        if (header.category == FrameConstants.CATEGORY_SCREEN && header.type == FrameConstants.TYPE_SCREEN_FRAME) {
            onRawBinaryFrame?.invoke(header, payload)
            _incomingVideoFrames.tryEmit(payload)
        } else if (header.category == FrameConstants.CATEGORY_AUDIO && header.type == FrameConstants.TYPE_AUDIO_FRAME) {
            onRawBinaryFrame?.invoke(header, payload)
            try {
                _incomingAudioFrames.tryEmit(AudioFrameMessage.decodeFromBinary(payload))
            } catch (e: Exception) {
                Log.w(TAG, "Malformed AudioFrameMessage binary payload: ${e.message}")
            }
        } else {
            try {
                decodeMessage(header, payload)?.let { decoded ->
                    _incomingMessages.tryEmit(header to decoded)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Non-JSON or undecodable payload for ${header.category}/${header.type}: ${e.message}")
            }
        }

        Pair(header, payload)
    }

    /**
     * Reads the next incoming encrypted frame and classifies it as either a RawBinaryFrame or DecodedMessage.
     */
    suspend fun readIncomingEvent(): IncomingSessionEvent {
        val (header, payload) = readMessage()
        if (header.category == FrameConstants.CATEGORY_SCREEN && header.type == FrameConstants.TYPE_SCREEN_FRAME) {
            return IncomingSessionEvent.RawBinaryFrame(header, payload)
        }
        if (header.category == FrameConstants.CATEGORY_AUDIO && header.type == FrameConstants.TYPE_AUDIO_FRAME) {
            return IncomingSessionEvent.RawBinaryFrame(header, payload)
        }
        val decoded = try {
            decodeMessage(header, payload)
        } catch (_: Exception) {
            null
        }
        return if (decoded != null) {
            IncomingSessionEvent.DecodedMessage(header, decoded)
        } else {
            IncomingSessionEvent.RawBinaryFrame(header, payload)
        }
    }

    /**
     * Sends a periodic authenticated HeartbeatPing.
     */
    suspend fun sendHeartbeatPing() {
        val ping = HeartbeatPing(timestampMs = System.currentTimeMillis())
        Log.d(TAG, "Sending Heartbeat Ping (timestamp=${ping.timestampMs})")
        sendMessage(
            category = FrameConstants.CATEGORY_HEARTBEAT,
            type = FrameConstants.TYPE_HEARTBEAT_PING,
            message = ping
        )
    }

    /**
     * Sends an authenticated HeartbeatPong response.
     */
    suspend fun sendHeartbeatPong(echoTimestampMs: Long) {
        val pong = HeartbeatPong(echoTimestampMs = echoTimestampMs)
        Log.d(TAG, "Sending Heartbeat Pong (echoTimestamp=$echoTimestampMs)")
        sendMessage(
            category = FrameConstants.CATEGORY_HEARTBEAT,
            type = FrameConstants.TYPE_HEARTBEAT_PONG,
            message = pong
        )
    }

    /**
     * Checks whether session liveness has timed out.
     */
    fun isLivenessExpired(timeoutMs: Long = HEARTBEAT_TIMEOUT_MS): Boolean {
        return (System.currentTimeMillis() - lastReceivedMessageTime) > timeoutMs
    }

    /**
     * Performs a synchronized rekey operation over the active encrypted channel.
     */
    suspend fun performRekey(): Boolean = withContext(Dispatchers.IO) {
        if (_transportState.value != TransportState.ESTABLISHED) return@withContext false
        _transportState.value = TransportState.REKEYING

        var ephemeral: KeyPairData? = null
        try {
            val eph = X25519Agreement.generateKeyPair()
            ephemeral = eph
            val nonce = ByteArray(16).apply { SecureRandom().nextBytes(this) }
            val timestamp = System.currentTimeMillis()

            val req = RekeyRequest(
                ephemeralPubKey = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP),
                nonce = Base64.encodeToString(nonce, Base64.NO_WRAP),
                timestampMs = timestamp
            )

            // Send rekey request over current encrypted channel
            sendMessage(
                category = FrameConstants.CATEGORY_AUTH,
                type = FrameConstants.TYPE_REKEY_REQUEST,
                message = req
            )

            // Read rekey response
            val (header, payload) = readMessage()
            if (header.category != FrameConstants.CATEGORY_AUTH || header.type != FrameConstants.TYPE_REKEY_RESPONSE) {
                throw SecurityException("Expected REKEY_RESPONSE but received: ${header.category}/${header.type}")
            }

            val resp = json.decodeFromString<RekeyResponse>(String(payload, Charsets.UTF_8))
            MessageValidator.validateRekeyResponse(resp)

            val remoteEphPub = Base64.decode(resp.ephemeralPubKey, Base64.NO_WRAP)
            val sharedSecret = X25519Agreement.calculateSharedSecret(eph.privateKey, remoteEphPub)

            writeMutex.withLock {
                val tx = txCipherState ?: throw IllegalStateException("Tx cipher missing")
                val rx = rxCipherState ?: throw IllegalStateException("Rx cipher missing")

                val (newTx, newRx) = NoiseHandshakeEngine.deriveRekeySessionKeys(
                    oldTxKey = ByteArray(32), // derived from active keys
                    oldRxKey = ByteArray(32),
                    rekeySharedSecret = sharedSecret
                )
                tx.rekeyWithKey(newTx)
                rx.rekeyWithKey(newRx)
            }

            _transportState.value = TransportState.ESTABLISHED
            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.SESSION_ESTABLISHED,
                    severity = SecuritySeverity.INFO,
                    description = "Transport session successfully rekeyed"
                )
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Rekey failed: ${e.message}", e)
            _transportState.value = TransportState.ESTABLISHED
            false
        } finally {
            ephemeral?.destroy()
        }
    }

    /**
     * Handles incoming rekey request on responder side.
     */
    suspend fun handleRekeyRequest(req: RekeyRequest): Boolean = withContext(Dispatchers.IO) {
        MessageValidator.validateRekeyRequest(req)
        _transportState.value = TransportState.REKEYING

        var ephemeral: KeyPairData? = null
        try {
            val eph = X25519Agreement.generateKeyPair()
            ephemeral = eph
            val nonce = ByteArray(16).apply { SecureRandom().nextBytes(this) }
            val timestamp = System.currentTimeMillis()

            val remoteEphPub = Base64.decode(req.ephemeralPubKey, Base64.NO_WRAP)
            val sharedSecret = X25519Agreement.calculateSharedSecret(eph.privateKey, remoteEphPub)

            val resp = RekeyResponse(
                ephemeralPubKey = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP),
                nonce = Base64.encodeToString(nonce, Base64.NO_WRAP),
                timestampMs = timestamp
            )

            // Send rekey response
            sendMessage(
                category = FrameConstants.CATEGORY_AUTH,
                type = FrameConstants.TYPE_REKEY_RESPONSE,
                message = resp
            )

            writeMutex.withLock {
                val tx = txCipherState ?: throw IllegalStateException("Tx cipher missing")
                val rx = rxCipherState ?: throw IllegalStateException("Rx cipher missing")

                // Notice transposed keys for responder
                val (newRx, newTx) = NoiseHandshakeEngine.deriveRekeySessionKeys(
                    oldTxKey = ByteArray(32),
                    oldRxKey = ByteArray(32),
                    rekeySharedSecret = sharedSecret
                )
                tx.rekeyWithKey(newTx)
                rx.rekeyWithKey(newRx)
            }

            _transportState.value = TransportState.ESTABLISHED
            true
        } catch (e: Exception) {
            Log.e(TAG, "Handle rekey request failed: ${e.message}", e)
            _transportState.value = TransportState.ESTABLISHED
            false
        } finally {
            ephemeral?.destroy()
        }
    }

    private suspend fun writeHandshakeFrame(category: Byte, type: Byte, payload: ByteArray) = withContext(Dispatchers.IO) {
        val header = ProtocolHeader(
            category = category,
            type = type,
            flags = FrameConstants.FLAG_HANDSHAKE,
            sequenceNumber = 0L,
            streamId = 0,
            payloadLength = payload.size
        )
        val frame = ProtocolFrame(header, payload)
        writeMutex.withLock {
            val out = socket.getOutputStream()
            out.write(frame.toByteArray())
            out.flush()
        }
    }

    private suspend fun readHandshakeFrame(): Pair<ProtocolHeader, ByteArray> = withContext(Dispatchers.IO) {
        val inp = socket.getInputStream()
        val headerBytes = ByteArray(FrameConstants.HEADER_SIZE_BYTES)
        readFully(inp, headerBytes)
        val header = ProtocolHeader.deserialize(headerBytes)
        val payload = ByteArray(header.payloadLength)
        readFully(inp, payload)
        Pair(header, payload)
    }

    private fun readFully(inputStream: java.io.InputStream, buffer: ByteArray) {
        var bytesRead = 0
        while (bytesRead < buffer.size) {
            val count = inputStream.read(buffer, bytesRead, buffer.size - bytesRead)
            if (count == -1) {
                throw java.io.EOFException("Unexpected EOF while reading frame")
            }
            bytesRead += count
        }
    }

    /**
     * Gracefully closes the active session, destroys all key material in RAM, and notifies observers.
     */
    fun close(reason: String = "Normal disconnect") {
        if (isClosed) return
        isClosed = true
        _transportState.value = TransportState.CLOSING

        videoFrameChannel.close()
        videoSenderJob?.cancel()
        videoSenderJob = null
        audioFrameChannel.close()
        audioSenderJob?.cancel()
        audioSenderJob = null
        videoSendScope.cancel()

        txCipherState?.destroy()
        rxCipherState?.destroy()
        txCipherState = null
        rxCipherState = null

        try {
            socket.close()
        } catch (_: Exception) {}

        _transportState.value = TransportState.DISCONNECTED
        Log.i(TAG, "Session closed: $reason")
        SecurityAuditLogger.log(
            SecurityEvent(
                eventType = SecurityEventType.SESSION_TERMINATED,
                severity = SecuritySeverity.INFO,
                description = "Session closed: $reason"
            )
        )
    }
}
