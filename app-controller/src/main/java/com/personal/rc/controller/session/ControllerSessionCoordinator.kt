package com.personal.rc.controller.session

import android.content.Context
import android.util.Base64
import com.personal.rc.controller.audio.PcmStreamPlayer
import com.personal.rc.controller.recording.M4aAudioRecorder
import com.personal.rc.controller.recording.Mp4StreamRecorder
import com.personal.rc.controller.service.ControllerForegroundService
import com.personal.rc.controller.video.H264SurfaceDecoder
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.network.discovery.DiscoveredAgent
import com.personal.rc.network.discovery.NsdDiscovery
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.network.session.ControllerPairingCoordinator
import com.personal.rc.network.socket.RelayClientConnector
import com.personal.rc.network.socket.SecureTcpClient
import com.personal.rc.network.socket.SecureTcpServer
import com.personal.rc.network.vault.VaultChunkDecryptor
import com.personal.rc.network.vault.VaultCrypto
import com.personal.rc.network.vault.VaultFileHeader
import com.personal.rc.network.vault.VaultRelayClient
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.AudioControlMessage
import com.personal.rc.protocol.model.AudioFrameMessage
import com.personal.rc.protocol.model.ControlGlobalAction
import com.personal.rc.protocol.model.ControlKey
import com.personal.rc.protocol.model.ControlModeMessage
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.HeartbeatPong
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.protocol.model.RecordingStateMessage
import com.personal.rc.protocol.model.RevokeCastMessage
import com.personal.rc.protocol.model.ScreenConfig
import com.personal.rc.protocol.model.ScreenStreamControl
import com.personal.rc.protocol.model.SessionClose
import com.personal.rc.protocol.model.TransportErrorMessage
import com.personal.rc.protocol.validator.MessageValidator
import com.personal.rc.storage.TrustStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.Socket

enum class ControllerState {
    DISCONNECTED,
    SEARCHING_AGENT,
    AGENT_FOUND,
    PAIRING_ACTIVE,
    SESSION_CONNECTED
}

class ControllerSessionCoordinator(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    val trustStore = TrustStore(context)
    private val nsdDiscovery = NsdDiscovery(context)
    private val tcpClient = SecureTcpClient()
    private val relayConnector = RelayClientConnector(tcpClient)
    private val pairingCoordinator = ControllerPairingCoordinator(trustStore)

    private val _controllerState = MutableStateFlow(ControllerState.DISCONNECTED)
    val controllerState = _controllerState.asStateFlow()

    private val _discoveredAgent = MutableStateFlow<DiscoveredAgent?>(null)
    val discoveredAgent = _discoveredAgent.asStateFlow()

    private val _activeSasCode = MutableStateFlow<String?>(null)
    val activeSasCode = _activeSasCode.asStateFlow()

    private val _screenConfigFlow = MutableStateFlow<ScreenConfig?>(null)
    val screenConfigFlow: StateFlow<ScreenConfig?> = _screenConfigFlow.asStateFlow()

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

    private val _isControlEnabledFlow = MutableStateFlow(true)
    val isControlEnabledFlow: StateFlow<Boolean> = _isControlEnabledFlow.asStateFlow()

    private val _isAudioListeningFlow = MutableStateFlow(false)
    val isAudioListeningFlow: StateFlow<Boolean> = _isAudioListeningFlow.asStateFlow()

    private val pcmPlayer = PcmStreamPlayer()

    private val _connectionError = MutableStateFlow<String?>(null)
    val connectionError: StateFlow<String?> = _connectionError.asStateFlow()

    private val _isRecordingFlow = MutableStateFlow(false)
    val isRecordingFlow: StateFlow<Boolean> = _isRecordingFlow.asStateFlow()

    private val _recordingDurationSecFlow = MutableStateFlow(0L)
    val recordingDurationSecFlow: StateFlow<Long> = _recordingDurationSecFlow.asStateFlow()

    private val _vaultSyncStatusFlow = MutableStateFlow<String?>(null)
    val vaultSyncStatusFlow: StateFlow<String?> = _vaultSyncStatusFlow.asStateFlow()

    private val _lastRecordingBannerFlow = MutableStateFlow<String?>(null)
    val lastRecordingBannerFlow: StateFlow<String?> = _lastRecordingBannerFlow.asStateFlow()

    private val _isAudioRecordingFlow = MutableStateFlow(false)
    val isAudioRecordingFlow: StateFlow<Boolean> = _isAudioRecordingFlow.asStateFlow()

    private val _audioRecordingDurationSecFlow = MutableStateFlow(0L)
    val audioRecordingDurationSecFlow: StateFlow<Long> = _audioRecordingDurationSecFlow.asStateFlow()

    private val _audioStatusMessageFlow = MutableStateFlow<String?>(null)
    val audioStatusMessageFlow: StateFlow<String?> = _audioStatusMessageFlow.asStateFlow()

    @Volatile
    private var activeSession: AuthenticatedSessionManager? = null
    private var sasConfirmationCallback: ((Boolean) -> Unit)? = null
    private var sessionJob: Job? = null

    private val recorderLock = Any()
    private var activeRecorder: Mp4StreamRecorder? = null
    private var activeM4aRecorder: M4aAudioRecorder? = null
    private var latestCodecConfigPacket: ByteArray? = null
    private var recordingTimerJob: Job? = null
    private var audioRecordingTimerJob: Job? = null

    @Volatile
    private var lastConnectionLabel: String? = null
    @Volatile
    private var lastSocketProvider: (suspend () -> Socket)? = null
    @Volatile
    private var manualDisconnectRequested: Boolean = false

    private val vaultSyncMutex = Mutex()

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    fun startDiscovery() {
        android.util.Log.i("ControllerCoordinator", "Starting NSD discovery for Agent...")
        _controllerState.value = ControllerState.SEARCHING_AGENT
        nsdDiscovery.startDiscovery { agent ->
            android.util.Log.i("ControllerCoordinator", "Discovered Agent: ${agent.serviceName} at ${agent.host.hostAddress}:${agent.port}")
            _discoveredAgent.value = agent
            _controllerState.value = ControllerState.AGENT_FOUND
        }
    }

    fun stopDiscovery() {
        android.util.Log.i("ControllerCoordinator", "Stopping NSD discovery")
        nsdDiscovery.stopDiscovery()
        if (_controllerState.value == ControllerState.SEARCHING_AGENT) {
            _controllerState.value = ControllerState.DISCONNECTED
        }
    }

    fun startPairing(onSasPrompt: (String) -> Unit) {
        val agent = _discoveredAgent.value ?: return
        _controllerState.value = ControllerState.PAIRING_ACTIVE

        scope.launch {
            try {
                android.util.Log.i("ControllerCoordinator", "Starting pairing with Agent at ${agent.host.hostAddress}:${agent.port}")
                val socket = tcpClient.connect(agent.host.hostAddress ?: "127.0.0.1", agent.port)
                val success = pairingCoordinator.executePairing(socket) { sasCode ->
                    _activeSasCode.value = sasCode
                    onSasPrompt(sasCode)
                    kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                        sasConfirmationCallback = { accepted ->
                            cont.resume(accepted, null)
                        }
                    }
                }

                if (success) {
                    android.util.Log.i("ControllerCoordinator", "Pairing succeeded! Pinned Agent identity.")
                    _controllerState.value = ControllerState.AGENT_FOUND
                } else {
                    android.util.Log.w("ControllerCoordinator", "Pairing failed.")
                    _controllerState.value = ControllerState.DISCONNECTED
                }
            } catch (e: Exception) {
                android.util.Log.e("ControllerCoordinator", "Pairing exception: ${e.message}", e)
                _controllerState.value = ControllerState.DISCONNECTED
            }
        }
    }

    fun confirmSas(accepted: Boolean) {
        sasConfirmationCallback?.invoke(accepted)
        sasConfirmationCallback = null
        _activeSasCode.value = null
    }

    fun connectDirect(host: String, port: Int = SecureTcpServer.DEFAULT_PORT) {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) {
            _connectionError.value = "Please enter an IP address"
            return
        }

        scope.launch {
            try {
                _connectionError.value = null
                val address = InetAddress.getByName(trimmedHost)
                val agent = DiscoveredAgent(
                    serviceName = "Direct ($trimmedHost)",
                    host = address,
                    port = port
                )
                _discoveredAgent.value = agent
                if (trustStore.isPaired()) {
                    connectSession()
                } else {
                    _controllerState.value = ControllerState.AGENT_FOUND
                }
            } catch (e: Exception) {
                android.util.Log.e("ControllerCoordinator", "Direct connect error: ${e.message}", e)
                _connectionError.value = "Connection failed: ${e.message}"
            }
        }
    }

    fun unpair() {
        disconnectSession()
        trustStore.unpair()
        _screenConfigFlow.value = null
        _connectionError.value = null
        _controllerState.value = if (_discoveredAgent.value != null) {
            ControllerState.AGENT_FOUND
        } else {
            ControllerState.DISCONNECTED
        }
    }

    fun startRelayPairing(
        host: String,
        port: Int = RelayClientConnector.DEFAULT_RELAY_PORT,
        token: String,
        onSasPrompt: (String) -> Unit = {}
    ) {
        val cleanHost = host.trim()
        val cleanToken = token.trim().lowercase()
        if (cleanHost.isEmpty()) {
            _connectionError.value = "Please enter a relay host"
            return
        }
        if (!RelayClientConnector.isValidToken(cleanToken)) {
            _connectionError.value = "Relay token must be 32 hex characters"
            return
        }

        trustStore.saveRelayConfig(host = cleanHost, port = port, token = cleanToken)
        _connectionError.value = null
        _controllerState.value = ControllerState.PAIRING_ACTIVE

        scope.launch {
            var socket: Socket? = null
            try {
                android.util.Log.i("ControllerCoordinator", "Starting relay pairing via $cleanHost:$port...")
                socket = relayConnector.connectAsController(cleanHost, port, cleanToken)
                val success = pairingCoordinator.executePairing(socket) { sasCode ->
                    _activeSasCode.value = sasCode
                    onSasPrompt(sasCode)
                    kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                        sasConfirmationCallback = { accepted ->
                            cont.resume(accepted, null)
                        }
                    }
                }

                if (success) {
                    android.util.Log.i("ControllerCoordinator", "Relay pairing succeeded! Pinned Agent identity.")
                    _controllerState.value = ControllerState.AGENT_FOUND
                } else {
                    android.util.Log.w("ControllerCoordinator", "Relay pairing failed or rejected.")
                    _connectionError.value = "Relay pairing failed or rejected"
                    _controllerState.value = ControllerState.DISCONNECTED
                }
            } catch (e: Exception) {
                android.util.Log.e("ControllerCoordinator", "Relay pairing exception: ${e.message}", e)
                _connectionError.value = "Relay pairing failed: ${e.message}"
                _controllerState.value = ControllerState.DISCONNECTED
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {}
            }
        }
    }

    fun connectViaRelay(
        host: String,
        port: Int = RelayClientConnector.DEFAULT_RELAY_PORT,
        token: String
    ) {
        val cleanHost = host.trim()
        val cleanToken = token.trim().lowercase()
        if (cleanHost.isEmpty()) {
            _connectionError.value = "Please enter a relay host"
            return
        }
        if (!RelayClientConnector.isValidToken(cleanToken)) {
            _connectionError.value = "Relay token must be 32 hex characters"
            return
        }

        trustStore.saveRelayConfig(host = cleanHost, port = port, token = cleanToken)
        if (!trustStore.isPaired()) {
            startRelayPairing(cleanHost, port, cleanToken)
            return
        }

        launchSession("Relay ($cleanHost:$port)") {
            relayConnector.connectAsController(cleanHost, port, cleanToken)
        }
    }

    fun connectSession() {
        val agent = _discoveredAgent.value ?: return
        if (!trustStore.isPaired()) {
            android.util.Log.w("ControllerCoordinator", "Cannot connect session: device is not paired.")
            return
        }

        val host = agent.host.hostAddress ?: "127.0.0.1"
        launchSession("LAN ($host:${agent.port})") {
            tcpClient.connect(host, agent.port)
        }
    }

    fun reconnectSavedPhone(): Boolean {
        val host = trustStore.getLastRelayHost()
        val port = trustStore.getLastRelayPort()
        val token = trustStore.getLastRoomToken()
        if (!trustStore.isPaired() || host.isBlank() || !RelayClientConnector.isValidToken(token)) {
            _connectionError.value = "No saved paired phone & relay config found"
            return false
        }
        connectViaRelay(host = host, port = port, token = token)
        return true
    }

    fun requestKeyFrameRefresh() {
        sendScreenStreamControl(start = true)
    }

    fun revokeRemoteCast(reason: String = "Revoked from Controller") {
        val session = activeSession ?: return
        if (!session.isEstablished) return
        _screenConfigFlow.value = null
        _audioStatusMessageFlow.value = "Remote Cast revoked on Agent"
        scope.launch {
            try {
                session.sendMessage(
                    category = FrameConstants.CATEGORY_SCREEN,
                    type = FrameConstants.TYPE_REVOKE_CAST,
                    message = RevokeCastMessage(reason = reason)
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending RevokeCastMessage: ${e.message}")
            }
        }
    }

    private fun launchSession(
        connectionLabel: String,
        socketProvider: suspend () -> Socket
    ) {
        _connectionError.value = null
        _screenConfigFlow.value = null
        manualDisconnectRequested = false
        lastConnectionLabel = connectionLabel
        lastSocketProvider = socketProvider

        sessionJob?.cancel()
        sessionJob = scope.launch {
            var session: AuthenticatedSessionManager? = null
            var heartbeatJob: Job? = null
            var watchdogJob: Job? = null
            var videoForwardJob: Job? = null
            var audioForwardJob: Job? = null

            try {
                android.util.Log.i("ControllerCoordinator", "Connecting session via $connectionLabel...")
                val socket = socketProvider()
                val activeSessionMgr = AuthenticatedSessionManager(socket, trustStore)
                session = activeSessionMgr

                val authSuccess = activeSessionMgr.initiateControllerSession()
                if (!authSuccess) {
                    android.util.Log.w("ControllerCoordinator", "Mutual authentication handshake failed.")
                    _connectionError.value = "Authentication handshake failed"
                    activeSessionMgr.close("Handshake failed")
                    _controllerState.value = ControllerState.DISCONNECTED
                    return@launch
                }

                activeSession = activeSessionMgr
                _isControlEnabledFlow.value = true
                _controllerState.value = ControllerState.SESSION_CONNECTED
                android.util.Log.i("ControllerCoordinator", "Session ESTABLISHED ($connectionLabel). Starting heartbeat, video, and reader loops.")

                // If background recording is enabled across a reconnect, prepare fresh segments
                if (_isRecordingFlow.value) {
                    ensureRecorderSegmentOpen()
                }
                if (_isAudioRecordingFlow.value) {
                    ensureM4aSegmentOpen()
                }

                // Forward incoming raw video frames
                videoForwardJob = launch {
                    activeSessionMgr.incomingVideoFrames.collect { frame ->
                        cacheCodecConfigIfPresent(frame)
                        writePacketToRecorderIfActive(frame)
                        _incomingVideoFrames.tryEmit(frame)
                    }
                }

                // Forward incoming PCM audio frames
                audioForwardJob = launch {
                    activeSessionMgr.incomingAudioFrames.collect { audioFrame ->
                        if (_isAudioListeningFlow.value) {
                            pcmPlayer.enqueue(audioFrame.pcmBytes)
                        }
                        writeAudioToRecorderIfActive(audioFrame)
                        writeAudioToM4aRecorderIfActive(audioFrame)
                        _incomingAudioFrames.tryEmit(audioFrame)
                    }
                }

                // Request screen streaming (and restore mic capture if active before reconnect)
                try {
                    activeSessionMgr.sendMessage(
                        category = FrameConstants.CATEGORY_SCREEN,
                        type = FrameConstants.TYPE_SCREEN_CONTROL,
                        message = ScreenStreamControl(start = true)
                    )
                    if (_isRecordingFlow.value) {
                        activeSessionMgr.sendMessage(
                            category = FrameConstants.CATEGORY_SCREEN,
                            type = FrameConstants.TYPE_RECORDING_STATE,
                            message = RecordingStateMessage(enabled = true)
                        )
                    }
                    if (_isAudioListeningFlow.value) {
                        pcmPlayer.start(PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ)
                    }
                    if (_isAudioListeningFlow.value || _isAudioRecordingFlow.value) {
                        activeSessionMgr.sendMessage(
                            category = FrameConstants.CATEGORY_AUDIO,
                            type = FrameConstants.TYPE_AUDIO_CONTROL,
                            message = AudioControlMessage(
                                enabled = true,
                                sampleRateHz = PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ
                            )
                        )
                    }
                } catch (e: Exception) {
                    android.util.Log.w("ControllerCoordinator", "Failed to send initial ScreenStreamControl(start=true): ${e.message}")
                }

                // Wait briefly so Agent closes any VAULT_PUSH upload after swapping sinks, then salvage Vault
                scope.launch {
                    delay(1_500L)
                    syncVaultRecordings()
                }

                // Launch Heartbeat Ping Loop
                heartbeatJob = launch {
                    var consecutiveFailures = 0
                    while (isActive && activeSessionMgr.isEstablished) {
                        delay(AuthenticatedSessionManager.HEARTBEAT_INTERVAL_MS)
                        if (!isActive || !activeSessionMgr.isEstablished) break
                        try {
                            activeSessionMgr.sendHeartbeatPing()
                            consecutiveFailures = 0
                        } catch (e: Exception) {
                            consecutiveFailures++
                            android.util.Log.w("ControllerCoordinator", "Failed sending Heartbeat Ping (attempt $consecutiveFailures): ${e.message}")
                            if (consecutiveFailures >= 3) {
                                android.util.Log.e("ControllerCoordinator", "Heartbeat Ping consecutive failure limit reached. Closing session.")
                                activeSessionMgr.close("Heartbeat send failure")
                                break
                            }
                        }
                    }
                }

                // Launch Liveness Watchdog Loop
                watchdogJob = launch {
                    while (isActive && activeSessionMgr.isEstablished) {
                        delay(AuthenticatedSessionManager.HEARTBEAT_INTERVAL_MS)
                        if (!isActive || !activeSessionMgr.isEstablished) break
                        if (activeSessionMgr.isLivenessExpired(AuthenticatedSessionManager.HEARTBEAT_TIMEOUT_MS)) {
                            android.util.Log.w("ControllerCoordinator", "Session liveness expired! No pong received for > ${AuthenticatedSessionManager.HEARTBEAT_TIMEOUT_MS}ms. Closing session.")
                            activeSessionMgr.close("Heartbeat timeout")
                            break
                        }
                    }
                }

                // Reader loop (blocks until frame received, error, or close)
                while (isActive && activeSessionMgr.isEstablished) {
                    val (header, payload) = activeSessionMgr.readMessage()
                    when (header.category) {
                        FrameConstants.CATEGORY_HEARTBEAT -> {
                            if (header.type == FrameConstants.TYPE_HEARTBEAT_PONG) {
                                val jsonStr = String(payload, Charsets.UTF_8)
                                val pong = json.decodeFromString<HeartbeatPong>(jsonStr)
                                MessageValidator.validateHeartbeatPong(pong)
                                android.util.Log.d("ControllerCoordinator", "Received valid Heartbeat Pong from Agent (echoed timestamp=${pong.echoTimestampMs})")
                            }
                        }
                        FrameConstants.CATEGORY_SCREEN -> {
                            when (header.type) {
                                FrameConstants.TYPE_SCREEN_CONFIG -> {
                                    val jsonStr = String(payload, Charsets.UTF_8)
                                    val config = json.decodeFromString<ScreenConfig>(jsonStr)
                                    MessageValidator.validateScreenConfig(config)
                                    _screenConfigFlow.value = config
                                    synchronized(recorderLock) {
                                        activeRecorder?.updateDimensions(config.width, config.height)
                                    }
                                    android.util.Log.i("ControllerCoordinator", "Received ScreenConfig: ${config.width}x${config.height} dpi=${config.dpi} orientation=${config.orientation}")
                                }
                                FrameConstants.TYPE_SCREEN_FRAME -> {
                                    // Already forwarded to _incomingVideoFrames via AuthenticatedSessionManager
                                }
                            }
                        }
                        FrameConstants.CATEGORY_AUDIO -> {
                            // Handled asynchronously via activeSessionMgr.incomingAudioFrames
                        }
                        FrameConstants.CATEGORY_CLOSE -> {
                            android.util.Log.i("ControllerCoordinator", "Received SessionClose message from Agent. Closing session.")
                            activeSessionMgr.close("Received SessionClose")
                            break
                        }
                        FrameConstants.CATEGORY_AUTH -> {
                            if (header.type == FrameConstants.TYPE_TRANSPORT_ERROR) {
                                try {
                                    val err = json.decodeFromString<TransportErrorMessage>(String(payload, Charsets.UTF_8))
                                    android.util.Log.w("ControllerCoordinator", "Agent reported error (${err.errorCode}): ${err.description}")
                                    _audioStatusMessageFlow.value = err.description
                                    _lastRecordingBannerFlow.value = err.description
                                    if (err.description.contains("RECORD_AUDIO", ignoreCase = true) ||
                                        err.description.contains("microphone", ignoreCase = true) ||
                                        err.description.contains("AudioRecord", ignoreCase = true)
                                    ) {
                                        _isAudioListeningFlow.value = false
                                        pcmPlayer.stop()
                                        if (_isAudioRecordingFlow.value) {
                                            stopAudioRecording()
                                        }
                                    }
                                } catch (e: Exception) {
                                    android.util.Log.w("ControllerCoordinator", "Malformed TransportErrorMessage: ${e.message}")
                                }
                            } else {
                                android.util.Log.d("ControllerCoordinator", "Received Auth frame type=${header.type}")
                            }
                        }
                        else -> {
                            android.util.Log.w("ControllerCoordinator", "Received unhandled category=${header.category}, type=${header.type}")
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.i("ControllerCoordinator", "Session loop ended: ${e.message}")
                if (activeSession == null) {
                    _connectionError.value = e.message ?: "Connection failed"
                }
                scope.launch { syncVaultRecordings() }
            } finally {
                videoForwardJob?.cancel()
                audioForwardJob?.cancel()
                heartbeatJob?.cancel()
                watchdogJob?.cancel()
                pcmPlayer.stop()
                if (!_isRecordingFlow.value) {
                    _isAudioListeningFlow.value = false
                }
                _isControlEnabledFlow.value = true
                finalizeCurrentRecordingSegment()
                finalizeCurrentM4aSegment()
                _screenConfigFlow.value = null
                session?.close("Session teardown")
                activeSession = null
                _controllerState.value = ControllerState.DISCONNECTED
                android.util.Log.i("ControllerCoordinator", "Controller session disconnected. State -> DISCONNECTED")
            }
        }
    }

    fun sendScreenStreamControl(
        start: Boolean,
        maxFps: Int = 10,
        bitrateBps: Int = 320_000,
        scale: Float = 0.32f
    ) {
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                val ctrl = ScreenStreamControl(
                    start = start,
                    maxFps = maxFps,
                    bitrateBps = bitrateBps,
                    scale = scale
                )
                MessageValidator.validateScreenStreamControl(ctrl)
                session.sendMessage(
                    category = FrameConstants.CATEGORY_SCREEN,
                    type = FrameConstants.TYPE_SCREEN_CONTROL,
                    message = ctrl
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending ScreenStreamControl: ${e.message}")
            }
        }
    }

    fun setControlEnabled(enabled: Boolean) {
        _isControlEnabledFlow.value = enabled
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                session.sendMessage(
                    category = FrameConstants.CATEGORY_CONTROL,
                    type = FrameConstants.TYPE_CONTROL_MODE,
                    message = ControlModeMessage(enabled = enabled)
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending ControlModeMessage: ${e.message}")
            }
        }
    }

    fun setAudioListening(enabled: Boolean) {
        if (_isAudioListeningFlow.value == enabled) return
        _isAudioListeningFlow.value = enabled
        if (enabled) {
            pcmPlayer.start(PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ)
        } else {
            pcmPlayer.stop()
        }

        val session = activeSession
        val shouldAgentStreamAudio = enabled || _isAudioRecordingFlow.value
        if (session != null && session.isEstablished) {
            scope.launch {
                try {
                    session.sendMessage(
                        category = FrameConstants.CATEGORY_AUDIO,
                        type = FrameConstants.TYPE_AUDIO_CONTROL,
                        message = AudioControlMessage(
                            enabled = shouldAgentStreamAudio,
                            sampleRateHz = PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ
                        )
                    )
                } catch (e: Exception) {
                    android.util.Log.w("ControllerCoordinator", "Failed sending AudioControlMessage: ${e.message}")
                }
            }
        }

        if (_isRecordingFlow.value) {
            // Rotate segment cleanly so AAC track is added/removed for subsequent capture
            finalizeCurrentRecordingSegment()
            ensureRecorderSegmentOpen()
        }
    }

    fun sendTap(xRatio: Float, yRatio: Float) {
        if (!_isControlEnabledFlow.value) return
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                val tap = ControlTap(
                    xRatio = xRatio.coerceIn(0.0f, 1.0f),
                    yRatio = yRatio.coerceIn(0.0f, 1.0f)
                )
                MessageValidator.validateTap(tap)
                session.sendMessage(
                    category = FrameConstants.CATEGORY_CONTROL,
                    type = FrameConstants.TYPE_CONTROL_TAP,
                    message = tap
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending ControlTap: ${e.message}")
            }
        }
    }

    fun sendSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 250L
    ) {
        if (!_isControlEnabledFlow.value) return
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                val swipe = ControlSwipe(
                    startXRatio = startX.coerceIn(0.0f, 1.0f),
                    startYRatio = startY.coerceIn(0.0f, 1.0f),
                    endXRatio = endX.coerceIn(0.0f, 1.0f),
                    endYRatio = endY.coerceIn(0.0f, 1.0f),
                    durationMs = durationMs.coerceIn(10L, 5_000L)
                )
                MessageValidator.validateSwipe(swipe)
                session.sendMessage(
                    category = FrameConstants.CATEGORY_CONTROL,
                    type = FrameConstants.TYPE_CONTROL_SWIPE,
                    message = swipe
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending ControlSwipe: ${e.message}")
            }
        }
    }

    fun sendGlobalAction(action: Int) {
        if (!_isControlEnabledFlow.value) return
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                val globalAction = ControlGlobalAction(action = action)
                MessageValidator.validateGlobalAction(globalAction)
                session.sendMessage(
                    category = FrameConstants.CATEGORY_CONTROL,
                    type = FrameConstants.TYPE_CONTROL_GLOBAL_ACTION,
                    message = globalAction
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending ControlGlobalAction: ${e.message}")
            }
        }
    }

    fun sendText(text: String) {
        if (!_isControlEnabledFlow.value) return
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                val textMsg = ControlText(text = text)
                MessageValidator.validateText(textMsg)
                session.sendMessage(
                    category = FrameConstants.CATEGORY_CONTROL,
                    type = FrameConstants.TYPE_CONTROL_TEXT,
                    message = textMsg
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending ControlText: ${e.message}")
            }
        }
    }

    fun sendKey(keyCode: Int) {
        if (!_isControlEnabledFlow.value) return
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                val keyMsg = ControlKey(keyCode = keyCode)
                MessageValidator.validateKey(keyMsg)
                session.sendMessage(
                    category = FrameConstants.CATEGORY_CONTROL,
                    type = FrameConstants.TYPE_CONTROL_KEY,
                    message = keyMsg
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending ControlKey: ${e.message}")
            }
        }
    }

    suspend fun performRekey(): Boolean {
        return activeSession?.performRekey() ?: false
    }

    suspend fun triggerKillSwitch(tier: Int = 1) {
        val session = activeSession ?: return
        val localIdentity = trustStore.getLocalIdentity() ?: return
        val timestamp = System.currentTimeMillis()
        val nonce = System.nanoTime()

        val killPayloadBytes = "KILL_REQUEST:$nonce:$timestamp:$tier".toByteArray(Charsets.UTF_8)
        val sig = Ed25519Signer.sign(localIdentity.privateKey, killPayloadBytes)

        val killMsg = KillRequest(
            controllerSignature = Base64.encodeToString(sig, Base64.NO_WRAP),
            sessionNonce = nonce,
            timestampMs = timestamp,
            tier = tier
        )

        try {
            android.util.Log.i("ControllerCoordinator", "Sending Emergency Kill Switch command (tier=$tier)...")
            session.sendMessage(
                category = FrameConstants.CATEGORY_KILL,
                type = FrameConstants.TYPE_KILL_REQUEST,
                message = killMsg
            )
        } finally {
            disconnectSession()
        }
    }

    fun disconnectSession() {
        android.util.Log.i("ControllerCoordinator", "disconnectSession invoked")
        manualDisconnectRequested = true
        lastSocketProvider = null
        lastConnectionLabel = null
        _isAudioListeningFlow.value = false
        pcmPlayer.stop()
        _isControlEnabledFlow.value = true
        if (_isRecordingFlow.value) {
            stopRecording()
        }
        if (_isAudioRecordingFlow.value) {
            stopAudioRecording()
        }
        val sessionToClose = activeSession
        activeSession = null
        sessionJob?.cancel()
        sessionJob = null
        _screenConfigFlow.value = null
        _controllerState.value = ControllerState.DISCONNECTED

        if (sessionToClose != null) {
            scope.launch {
                try {
                    withTimeoutOrNull(500L) {
                        if (sessionToClose.isEstablished) {
                            sessionToClose.sendMessage(
                                category = FrameConstants.CATEGORY_AUDIO,
                                type = FrameConstants.TYPE_AUDIO_CONTROL,
                                message = AudioControlMessage(enabled = false)
                            )
                            sessionToClose.sendMessage(
                                category = FrameConstants.CATEGORY_SCREEN,
                                type = FrameConstants.TYPE_SCREEN_CONTROL,
                                message = ScreenStreamControl(start = false)
                            )
                            sessionToClose.sendMessage(
                                category = FrameConstants.CATEGORY_CLOSE,
                                type = FrameConstants.TYPE_SESSION_CLOSE,
                                message = SessionClose(reasonCode = 0, description = "User disconnect")
                            )
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    sessionToClose.close("User disconnect")
                }
            }
        }
    }

    fun startRecording() {
        if (_isRecordingFlow.value) return
        _isRecordingFlow.value = true
        _recordingDurationSecFlow.value = 0L
        _lastRecordingBannerFlow.value = null
        ensureRecorderSegmentOpen()
        ControllerForegroundService.ensureRunning(context)

        recordingTimerJob?.cancel()
        recordingTimerJob = scope.launch {
            while (isActive && _isRecordingFlow.value) {
                delay(1_000L)
                if (_isRecordingFlow.value) {
                    _recordingDurationSecFlow.value += 1L
                }
            }
        }

        sendRecordingState(enabled = true)
        // Ask encoder to restart or emit fresh stream/keyframe cleanly when recording begins
        sendScreenStreamControl(start = true)
    }

    fun stopRecording() {
        if (!_isRecordingFlow.value) return
        _isRecordingFlow.value = false
        recordingTimerJob?.cancel()
        recordingTimerJob = null
        finalizeCurrentRecordingSegment()
        sendRecordingState(enabled = false)
    }

    fun clearRecordingBanner() {
        _lastRecordingBannerFlow.value = null
    }

    fun startAudioRecording() {
        if (_isAudioRecordingFlow.value) return
        _isAudioRecordingFlow.value = true
        _audioRecordingDurationSecFlow.value = 0L
        _audioStatusMessageFlow.value = null
        ensureM4aSegmentOpen()
        ControllerForegroundService.ensureRunning(context)

        audioRecordingTimerJob?.cancel()
        audioRecordingTimerJob = scope.launch {
            while (isActive && _isAudioRecordingFlow.value) {
                delay(1_000L)
                if (_isAudioRecordingFlow.value) {
                    _audioRecordingDurationSecFlow.value += 1L
                }
            }
        }

        val session = activeSession
        if (session != null && session.isEstablished) {
            scope.launch {
                try {
                    session.sendMessage(
                        category = FrameConstants.CATEGORY_AUDIO,
                        type = FrameConstants.TYPE_AUDIO_CONTROL,
                        message = AudioControlMessage(
                            enabled = true,
                            sampleRateHz = PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ
                        )
                    )
                } catch (e: Exception) {
                    android.util.Log.w("ControllerCoordinator", "Failed starting Agent mic for M4A recording: ${e.message}")
                }
            }
        }
    }

    fun stopAudioRecording() {
        if (!_isAudioRecordingFlow.value) return
        _isAudioRecordingFlow.value = false
        audioRecordingTimerJob?.cancel()
        audioRecordingTimerJob = null
        finalizeCurrentM4aSegment()

        if (!_isAudioListeningFlow.value) {
            val session = activeSession
            if (session != null && session.isEstablished) {
                scope.launch {
                    try {
                        session.sendMessage(
                            category = FrameConstants.CATEGORY_AUDIO,
                            type = FrameConstants.TYPE_AUDIO_CONTROL,
                            message = AudioControlMessage(
                                enabled = false,
                                sampleRateHz = PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ
                            )
                        )
                    } catch (e: Exception) {
                        android.util.Log.w("ControllerCoordinator", "Failed stopping Agent mic after M4A stop: ${e.message}")
                    }
                }
            }
        }
    }

    fun clearAudioStatusMessage() {
        _audioStatusMessageFlow.value = null
    }

    fun onNetworkLost() {
        finalizeCurrentRecordingSegment()
        finalizeCurrentM4aSegment()
        activeSession?.close("Connectivity lost")
    }

    fun onNetworkRestored() {
        scope.launch {
            val recordingWanted = _isRecordingFlow.value || _isAudioRecordingFlow.value
            if (recordingWanted && !manualDisconnectRequested &&
                _controllerState.value == ControllerState.DISCONNECTED
            ) {
                val label = lastConnectionLabel
                val provider = lastSocketProvider
                if (label != null && provider != null) {
                    delay(500L)
                    if ((_isRecordingFlow.value || _isAudioRecordingFlow.value) &&
                        !manualDisconnectRequested &&
                        _controllerState.value == ControllerState.DISCONNECTED
                    ) {
                        android.util.Log.i("ControllerCoordinator", "Auto-reconnecting background recording session via $label...")
                        launchSession(label, provider)
                        return@launch
                    }
                }
            }
            syncVaultRecordings()
        }
    }

    fun triggerVaultSync() {
        scope.launch {
            syncVaultRecordings()
        }
    }

    suspend fun syncVaultRecordings() {
        val relayHost = trustStore.getRelayHost()
        val relayPort = trustStore.getRelayPort()
        val relayToken = trustStore.getRelayToken()
        val localIdentity = trustStore.getLocalIdentity()
        val peerPubKey = trustStore.getPinnedPeerPublicKey()

        if (!trustStore.isPaired() || relayHost.isBlank() ||
            !RelayClientConnector.isValidToken(relayToken) ||
            localIdentity == null || peerPubKey == null
        ) {
            return
        }

        vaultSyncMutex.withLock {
            val masterKey = VaultCrypto.deriveMasterVaultKey(
                localPublicKey = localIdentity.publicKey,
                peerPublicKey = peerPubKey,
                relayToken = relayToken
            )

            var files = emptyList<com.personal.rc.network.vault.VaultFileEntry>()
            val backoffsMs = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L)
            for ((attempt, delayMs) in backoffsMs.withIndex()) {
                try {
                    files = VaultRelayClient.listFiles(relayHost, relayPort, relayToken)
                    break
                } catch (e: Exception) {
                    android.util.Log.w("ControllerCoordinator", "Vault list attempt ${attempt + 1} failed: ${e.message}")
                    if (attempt < backoffsMs.lastIndex) {
                        delay(delayMs)
                    } else {
                        return@withLock
                    }
                }
            }

            if (files.isEmpty()) {
                return@withLock
            }

            ControllerForegroundService.ensureRunning(context)
            var savedCount = 0
            try {
                for ((index, entry) in files.withIndex()) {
                    _vaultSyncStatusFlow.value = "Syncing VPS Vault (${index + 1}/${files.size})..."
                    var deleteAfterSync = false
                    try {
                        VaultRelayClient.downloadFile(relayHost, relayPort, relayToken, entry.name) { input ->
                            val header = VaultFileHeader.readFrom(input)
                            if (header == null) {
                                // Incomplete/empty header (< 24 bytes): safe to purge orphan file
                                deleteAfterSync = true
                                return@downloadFile
                            }
                            val fileKey = VaultCrypto.deriveFileKey(masterKey, header.fileSalt)
                            val decryptor = VaultChunkDecryptor(fileKey)
                            val prefix = entry.name.substringBeforeLast('.').ifBlank { "RC_VAULT" }
                            val saved = Mp4StreamRecorder.remuxFromVaultStream(
                                context = context,
                                initialWidth = header.width,
                                initialHeight = header.height,
                                decryptor = decryptor,
                                input = input,
                                fileNamePrefix = prefix
                            )
                            if (saved) {
                                savedCount++
                            }
                            deleteAfterSync = true
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("ControllerCoordinator", "Failed syncing vault file ${entry.name}: ${e.message}")
                    }

                    if (deleteAfterSync) {
                        try {
                            VaultRelayClient.deleteFile(relayHost, relayPort, relayToken, entry.name)
                        } catch (e: Exception) {
                            android.util.Log.w("ControllerCoordinator", "Failed deleting ${entry.name} from vault: ${e.message}")
                        }
                    }
                }
            } finally {
                _vaultSyncStatusFlow.value = null
            }

            if (savedCount > 0) {
                _lastRecordingBannerFlow.value = "Vault synced $savedCount recording(s) to Movies/RemoteControl & wiped VPS"
            }
        }
    }

    private fun sendRecordingState(enabled: Boolean) {
        val session = activeSession ?: return
        if (!session.isEstablished) return
        scope.launch {
            try {
                session.sendMessage(
                    category = FrameConstants.CATEGORY_SCREEN,
                    type = FrameConstants.TYPE_RECORDING_STATE,
                    message = RecordingStateMessage(enabled = enabled)
                )
            } catch (e: Exception) {
                android.util.Log.w("ControllerCoordinator", "Failed sending RecordingStateMessage: ${e.message}")
            }
        }
    }

    private fun ensureRecorderSegmentOpen() {
        synchronized(recorderLock) {
            if (activeRecorder != null) return
            val cfg = _screenConfigFlow.value
            val recorder = Mp4StreamRecorder(
                context = context,
                width = cfg?.width ?: 432,
                height = cfg?.height ?: 960,
                displayNamePrefix = "RC",
                expectAudio = _isAudioListeningFlow.value || _isAudioRecordingFlow.value,
                audioSampleRateHz = PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ
            )
            latestCodecConfigPacket?.let { configPacket ->
                recorder.writeEncodedPacket(configPacket)
            }
            activeRecorder = recorder
        }
    }

    private fun finalizeCurrentRecordingSegment() {
        val recorder = synchronized(recorderLock) {
            activeRecorder.also { activeRecorder = null }
        } ?: return
        val savedUri = recorder.finalizeAndSave()
        if (savedUri != null) {
            val dest = if (recorder.isAudioOnly()) "Music/RemoteControl/" else "Movies/RemoteControl/"
            _lastRecordingBannerFlow.value = "Saved recording segment to $dest"
        }
    }

    private fun cacheCodecConfigIfPresent(frame: ByteArray) {
        if (frame.size <= H264SurfaceDecoder.FRAME_HEADER_SIZE_BYTES) return
        val flags = frame[8]
        if ((flags.toInt() and H264SurfaceDecoder.FLAG_CODEC_CONFIG.toInt()) != 0) {
            synchronized(recorderLock) {
                latestCodecConfigPacket = frame
            }
        }
    }

    private fun writePacketToRecorderIfActive(frame: ByteArray) {
        if (!_isRecordingFlow.value) return
        val recorder = synchronized(recorderLock) { activeRecorder } ?: return
        recorder.writeEncodedPacket(frame)
    }

    private fun writeAudioToRecorderIfActive(audioFrame: AudioFrameMessage) {
        if (!_isRecordingFlow.value) return
        val recorder = synchronized(recorderLock) { activeRecorder } ?: return
        recorder.writeAudioPcm(audioFrame.timestampUs, audioFrame.pcmBytes)
    }

    private fun ensureM4aSegmentOpen() {
        synchronized(recorderLock) {
            if (activeM4aRecorder != null) return
            activeM4aRecorder = M4aAudioRecorder(
                context = context,
                sampleRateHz = PcmStreamPlayer.DEFAULT_SAMPLE_RATE_HZ
            )
        }
    }

    private fun finalizeCurrentM4aSegment() {
        val m4aRecorder = synchronized(recorderLock) {
            activeM4aRecorder.also { activeM4aRecorder = null }
        } ?: return
        val saved = m4aRecorder.stopAndSave()
        if (saved != null) {
            val banner = "Saved ${saved.fileName} to Music/RemoteControl/"
            _audioStatusMessageFlow.value = banner
            _lastRecordingBannerFlow.value = banner
        }
    }

    private fun writeAudioToM4aRecorderIfActive(audioFrame: AudioFrameMessage) {
        if (!_isAudioRecordingFlow.value) return
        val m4aRecorder = synchronized(recorderLock) { activeM4aRecorder } ?: return
        m4aRecorder.writePcm(audioFrame.timestampUs, audioFrame.pcmBytes)
    }
}
