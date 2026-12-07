package com.personal.rc.controller.session

import android.content.Context
import android.util.Base64
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.network.discovery.DiscoveredAgent
import com.personal.rc.network.discovery.NsdDiscovery
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.network.session.ControllerPairingCoordinator
import com.personal.rc.network.socket.RelayClientConnector
import com.personal.rc.network.socket.SecureTcpClient
import com.personal.rc.network.socket.SecureTcpServer
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.ControlGlobalAction
import com.personal.rc.protocol.model.ControlKey
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.HeartbeatPong
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.protocol.model.ScreenConfig
import com.personal.rc.protocol.model.ScreenStreamControl
import com.personal.rc.protocol.model.SessionClose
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
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingVideoFrames: SharedFlow<ByteArray> = _incomingVideoFrames.asSharedFlow()

    private val _connectionError = MutableStateFlow<String?>(null)
    val connectionError: StateFlow<String?> = _connectionError.asStateFlow()

    @Volatile
    private var activeSession: AuthenticatedSessionManager? = null
    private var sasConfirmationCallback: ((Boolean) -> Unit)? = null
    private var sessionJob: Job? = null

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

    private fun launchSession(
        connectionLabel: String,
        socketProvider: suspend () -> Socket
    ) {
        _connectionError.value = null
        _screenConfigFlow.value = null

        sessionJob?.cancel()
        sessionJob = scope.launch {
            var session: AuthenticatedSessionManager? = null
            var heartbeatJob: Job? = null
            var watchdogJob: Job? = null
            var videoForwardJob: Job? = null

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
                _controllerState.value = ControllerState.SESSION_CONNECTED
                android.util.Log.i("ControllerCoordinator", "Session ESTABLISHED ($connectionLabel). Starting heartbeat, video, and reader loops.")

                // Forward incoming raw video frames
                videoForwardJob = launch {
                    activeSessionMgr.incomingVideoFrames.collect { frame ->
                        _incomingVideoFrames.tryEmit(frame)
                    }
                }

                // Request screen streaming automatically upon establishing session
                try {
                    activeSessionMgr.sendMessage(
                        category = FrameConstants.CATEGORY_SCREEN,
                        type = FrameConstants.TYPE_SCREEN_CONTROL,
                        message = ScreenStreamControl(start = true)
                    )
                } catch (e: Exception) {
                    android.util.Log.w("ControllerCoordinator", "Failed to send initial ScreenStreamControl(start=true): ${e.message}")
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
                                    android.util.Log.i("ControllerCoordinator", "Received ScreenConfig: ${config.width}x${config.height} dpi=${config.dpi} orientation=${config.orientation}")
                                }
                                FrameConstants.TYPE_SCREEN_FRAME -> {
                                    // Already forwarded to _incomingVideoFrames via AuthenticatedSessionManager
                                }
                            }
                        }
                        FrameConstants.CATEGORY_CLOSE -> {
                            android.util.Log.i("ControllerCoordinator", "Received SessionClose message from Agent. Closing session.")
                            activeSessionMgr.close("Received SessionClose")
                            break
                        }
                        FrameConstants.CATEGORY_AUTH -> {
                            android.util.Log.d("ControllerCoordinator", "Received Auth frame type=${header.type}")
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
            } finally {
                videoForwardJob?.cancel()
                heartbeatJob?.cancel()
                watchdogJob?.cancel()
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
        maxFps: Int = 20,
        bitrateBps: Int = 1_500_000,
        scale: Float = 0.5f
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

    fun sendTap(xRatio: Float, yRatio: Float) {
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
}
