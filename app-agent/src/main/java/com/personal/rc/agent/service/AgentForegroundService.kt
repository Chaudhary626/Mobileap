package com.personal.rc.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.personal.rc.agent.input.RemoteAccessibilityService
import com.personal.rc.agent.screen.ScreenStreamEncoder
import com.personal.rc.network.discovery.NsdAdvertiser
import com.personal.rc.network.session.AgentPairingCoordinator
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.network.socket.RelayClientConnector
import com.personal.rc.network.socket.SecureTcpServer
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.ControlGlobalAction
import com.personal.rc.protocol.model.ControlKey
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.ScreenStreamControl
import com.personal.rc.protocol.validator.MessageValidator
import com.personal.rc.storage.TrustStore
import com.personal.rc.storage.audit.SecurityAuditLogger
import com.personal.rc.storage.audit.SecurityEvent
import com.personal.rc.storage.audit.SecurityEventType
import com.personal.rc.storage.audit.SecuritySeverity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Socket

enum class AgentServiceState {
    STOPPED,
    READY_PAIRED,
    PAIRING_MODE,
    SESSION_ACTIVE
}

enum class RelayConnectionState {
    DISABLED,
    CONNECTING,
    WAITING_FOR_CONTROLLER,
    BRIDGED,
    ERROR
}

class AgentForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "rc_agent_service_channel"
        const val NOTIFICATION_ID = 1001

        private val _serviceState = MutableStateFlow(AgentServiceState.STOPPED)
        val serviceState = _serviceState.asStateFlow()

        private val _activeSasCode = MutableStateFlow<String?>(null)
        val activeSasCode = _activeSasCode.asStateFlow()

        private var sasConfirmationCallback: ((Boolean) -> Unit)? = null

        @Volatile
        private var mediaProjectionResultCode: Int? = null

        @Volatile
        private var mediaProjectionData: Intent? = null

        private val _isScreenCaptureGranted = MutableStateFlow(false)
        val isScreenCaptureGranted = _isScreenCaptureGranted.asStateFlow()

        private val _relayState = MutableStateFlow(RelayConnectionState.DISABLED)
        val relayState = _relayState.asStateFlow()

        private val _relayErrorMessage = MutableStateFlow<String?>(null)
        val relayErrorMessage = _relayErrorMessage.asStateFlow()

        fun setMediaProjectionPermission(resultCode: Int, data: Intent) {
            mediaProjectionResultCode = resultCode
            mediaProjectionData = Intent(data)
            _isScreenCaptureGranted.value = true
        }

        fun clearMediaProjectionPermission() {
            mediaProjectionResultCode = null
            mediaProjectionData = null
            _isScreenCaptureGranted.value = false
        }

        fun confirmSas(accepted: Boolean) {
            sasConfirmationCallback?.invoke(accepted)
            sasConfirmationCallback = null
            _activeSasCode.value = null
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private lateinit var trustStore: TrustStore
    private lateinit var tcpServer: SecureTcpServer
    private lateinit var nsdAdvertiser: NsdAdvertiser
    private lateinit var pairingCoordinator: AgentPairingCoordinator
    private val relayConnector = RelayClientConnector()

    @Volatile
    private var pendingRelaySocket: Socket? = null

    @Volatile
    private var activeMediaProjection: MediaProjection? = null

    @Volatile
    private var activeScreenEncoder: ScreenStreamEncoder? = null

    override fun onCreate() {
        super.onCreate()
        trustStore = TrustStore(applicationContext)
        nsdAdvertiser = NsdAdvertiser(applicationContext)
        pairingCoordinator = AgentPairingCoordinator(trustStore)
        tcpServer = SecureTcpServer()

        createNotificationChannel()
        startForegroundConnectedDevice("Agent listening for connections...")
        startAgent()
    }

    private fun startAgent() {
        serviceScope.launch {
            trustStore.isPairedFlow.collect { paired ->
                if (paired) {
                    if (_serviceState.value != AgentServiceState.SESSION_ACTIVE) {
                        _serviceState.value = AgentServiceState.READY_PAIRED
                    }
                } else {
                    _serviceState.value = AgentServiceState.PAIRING_MODE
                }
            }
        }

        // Start NSD advertisement
        nsdAdvertiser.startAdvertising(SecureTcpServer.DEFAULT_PORT)

        // Start LAN TCP Server
        tcpServer.start { clientSocket ->
            handleClientSocket(clientSocket)
        }

        // Start Internet Relay supervisor
        startRelayLoop()
    }

    private data class RelaySettingsSnapshot(
        val enabled: Boolean,
        val host: String,
        val port: Int,
        val token: String
    )

    private fun startRelayLoop() {
        serviceScope.launch {
            combine(
                trustStore.relayEnabledFlow,
                trustStore.relayHostFlow,
                trustStore.relayPortFlow,
                trustStore.relayTokenFlow
            ) { enabled, host, port, token ->
                RelaySettingsSnapshot(enabled, host, port, token)
            }.collectLatest { settings ->
                closePendingRelaySocket()

                if (!settings.enabled) {
                    _relayState.value = RelayConnectionState.DISABLED
                    _relayErrorMessage.value = null
                    return@collectLatest
                }

                if (settings.host.isBlank() || !RelayClientConnector.isValidToken(settings.token)) {
                    _relayState.value = RelayConnectionState.ERROR
                    _relayErrorMessage.value = "Invalid relay host or 32-hex room token"
                    return@collectLatest
                }

                var backoffMs = 2_000L
                while (isActive) {
                    if (_serviceState.value == AgentServiceState.SESSION_ACTIVE) {
                        delay(1_000L)
                        continue
                    }

                    _relayState.value = RelayConnectionState.CONNECTING
                    _relayErrorMessage.value = null

                    try {
                        val bridgedSocket = relayConnector.connectAsAgentAndWaitForBridge(
                            host = settings.host,
                            port = settings.port,
                            token = settings.token
                        ) { sock ->
                            pendingRelaySocket = sock
                            _relayState.value = RelayConnectionState.WAITING_FOR_CONTROLLER
                        }

                        pendingRelaySocket = null
                        _relayState.value = RelayConnectionState.BRIDGED
                        backoffMs = 2_000L

                        try {
                            handleClientSocket(bridgedSocket)
                        } finally {
                            try {
                                bridgedSocket.close()
                            } catch (_: Exception) {}
                        }
                        delay(500L)
                    } catch (e: CancellationException) {
                        closePendingRelaySocket()
                        throw e
                    } catch (e: Exception) {
                        closePendingRelaySocket()
                        _relayState.value = RelayConnectionState.ERROR
                        _relayErrorMessage.value = e.message ?: "Relay connection failed"
                        android.util.Log.w("AgentService", "Relay loop error (retry in ${backoffMs}ms): ${e.message}")
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                    }
                }
            }
        }
    }

    private fun closePendingRelaySocket() {
        val sock = pendingRelaySocket
        pendingRelaySocket = null
        if (sock != null) {
            try {
                sock.close()
            } catch (_: Exception) {}
        }
    }

    private suspend fun handleClientSocket(clientSocket: Socket) {
        if (!trustStore.isPaired()) {
            // Execute pairing flow
            android.util.Log.i("AgentService", "Client connected in pairing mode. Executing pairing...")
            _serviceState.value = AgentServiceState.PAIRING_MODE
            pairingCoordinator.executePairing(clientSocket) { sasCode ->
                _activeSasCode.value = sasCode
                kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                    sasConfirmationCallback = { accepted ->
                        cont.resume(accepted, null)
                    }
                }
            }
            if (trustStore.isPaired()) {
                android.util.Log.i("AgentService", "Pairing completed successfully. State -> READY_PAIRED")
                _serviceState.value = AgentServiceState.READY_PAIRED
            } else {
                android.util.Log.i("AgentService", "Pairing failed or rejected. State -> PAIRING_MODE")
                _serviceState.value = AgentServiceState.PAIRING_MODE
            }
        } else {
            // Enforce strict 1-to-1 active session limit
            if (_serviceState.value == AgentServiceState.SESSION_ACTIVE) {
                android.util.Log.w("AgentService", "Rejecting incoming connection: another session is already active.")
                try { clientSocket.close() } catch (_: Exception) {}
                return
            }

            // Execute secure session flow
            android.util.Log.i("AgentService", "Paired client connected. Initiating handshake response...")
            val session = AuthenticatedSessionManager(clientSocket, trustStore)
            var watchdogJob: kotlinx.coroutines.Job? = null
            try {
                val authSuccess = session.respondAgentSession()
                if (authSuccess) {
                    _serviceState.value = AgentServiceState.SESSION_ACTIVE
                    android.util.Log.i("AgentService", "Mutual authentication succeeded. Session ESTABLISHED. State -> SESSION_ACTIVE")

                    // Launch Heartbeat / Liveness watchdog
                    watchdogJob = serviceScope.launch {
                        while (isActive && session.isEstablished) {
                            kotlinx.coroutines.delay(AuthenticatedSessionManager.HEARTBEAT_INTERVAL_MS)
                            if (!isActive || !session.isEstablished) break
                            if (session.isLivenessExpired(AuthenticatedSessionManager.HEARTBEAT_TIMEOUT_MS)) {
                                android.util.Log.w("AgentService", "Session liveness expired! No heartbeat for > ${AuthenticatedSessionManager.HEARTBEAT_TIMEOUT_MS}ms. Closing session.")
                                session.close("Heartbeat timeout")
                                break
                            }
                        }
                    }

                    while (session.isEstablished) {
                        val (header, payload) = session.readMessage()
                        when (header.category) {
                            FrameConstants.CATEGORY_HEARTBEAT -> {
                                if (header.type == FrameConstants.TYPE_HEARTBEAT_PING) {
                                    val jsonStr = String(payload, Charsets.UTF_8)
                                    val ping = json.decodeFromString<com.personal.rc.protocol.model.HeartbeatPing>(jsonStr)
                                    com.personal.rc.protocol.validator.MessageValidator.validateHeartbeatPing(ping)
                                    android.util.Log.d("AgentService", "Received Heartbeat Ping (timestamp=${ping.timestampMs}), sending Pong...")
                                    session.sendHeartbeatPong(ping.timestampMs)
                                }
                            }
                            FrameConstants.CATEGORY_AUTH -> {
                                if (header.type == FrameConstants.TYPE_REKEY_REQUEST) {
                                    val jsonStr = String(payload, Charsets.UTF_8)
                                    val rekeyReq = json.decodeFromString<com.personal.rc.protocol.model.RekeyRequest>(jsonStr)
                                    android.util.Log.i("AgentService", "Received RekeyRequest from Controller. Handling rekey...")
                                    session.handleRekeyRequest(rekeyReq)
                                }
                            }
                            FrameConstants.CATEGORY_KILL -> {
                                if (header.type == FrameConstants.TYPE_KILL_REQUEST) {
                                    val jsonStr = String(payload, Charsets.UTF_8)
                                    val killReq = json.decodeFromString<com.personal.rc.protocol.model.KillRequest>(jsonStr)
                                    com.personal.rc.protocol.validator.MessageValidator.validateKillRequest(killReq)

                                    val pinnedPeerKey = trustStore.getPinnedPeerPublicKey()
                                    if (pinnedPeerKey != null) {
                                        val killPayloadBytes = "KILL_REQUEST:${killReq.sessionNonce}:${killReq.timestampMs}:${killReq.tier}".toByteArray(Charsets.UTF_8)
                                        val sigBytes = android.util.Base64.decode(killReq.controllerSignature, android.util.Base64.NO_WRAP)
                                        val isSigValid = com.personal.rc.crypto.ec.Ed25519Signer.verify(pinnedPeerKey, killPayloadBytes, sigBytes)
                                        if (isSigValid) {
                                            android.util.Log.w("AgentService", "EMERGENCY KILL SWITCH ACTIVATED! Wiping all trust store keys.")
                                            stopScreenStreaming()
                                            try { activeMediaProjection?.stop() } catch (_: Exception) {}
                                            activeMediaProjection = null
                                            clearMediaProjectionPermission()
                                            closePendingRelaySocket()
                                            _relayState.value = RelayConnectionState.DISABLED
                                            trustStore.wipeAll()
                                            session.close("Emergency Kill Switch Activated")
                                            _serviceState.value = AgentServiceState.PAIRING_MODE
                                            break
                                        } else {
                                            android.util.Log.e("AgentService", "Invalid KillRequest signature! Command rejected.")
                                        }
                                    }
                                }
                            }
                            FrameConstants.CATEGORY_CONTROL -> {
                                handleControlFrame(header.type, payload)
                            }
                            FrameConstants.CATEGORY_SCREEN -> {
                                if (header.type == FrameConstants.TYPE_SCREEN_CONTROL) {
                                    handleScreenControl(session, payload)
                                }
                            }
                            FrameConstants.CATEGORY_CLOSE -> {
                                android.util.Log.i("AgentService", "Received SessionClose message from Controller. Closing session.")
                                session.close("Received SessionClose")
                                break
                            }
                            else -> {
                                android.util.Log.w("AgentService", "Unhandled message category: ${header.category}, type: ${header.type}")
                            }
                        }
                    }
                } else {
                    android.util.Log.w("AgentService", "Handshake response failed or rejected.")
                }
            } catch (e: Exception) {
                android.util.Log.i("AgentService", "Session loop ended: ${e.message}")
                session.close("Session exception: ${e.message}")
            } finally {
                stopScreenStreaming()
                watchdogJob?.cancel()
                session.close("Session loop ended")
                val nextState = if (trustStore.isPaired()) AgentServiceState.READY_PAIRED else AgentServiceState.PAIRING_MODE
                _serviceState.value = nextState
                android.util.Log.i("AgentService", "Agent session teardown complete. State -> $nextState")
            }
        }
    }

    private fun handleControlFrame(type: Byte, payload: ByteArray) {
        val accessibilityService = RemoteAccessibilityService.instance
        if (accessibilityService == null) {
            SecurityAuditLogger.log(
                SecurityEvent(
                    eventType = SecurityEventType.ACCESSIBILITY_SERVICE_DISABLED,
                    severity = SecuritySeverity.WARNING,
                    description = "Dropped control command type=$type: RemoteAccessibilityService is not enabled"
                )
            )
            return
        }

        val jsonStr = String(payload, Charsets.UTF_8)
        try {
            when (type) {
                FrameConstants.TYPE_CONTROL_TAP -> {
                    val tap = json.decodeFromString<ControlTap>(jsonStr)
                    MessageValidator.validateTap(tap)
                    accessibilityService.injectTap(tap.xRatio, tap.yRatio)
                }
                FrameConstants.TYPE_CONTROL_SWIPE -> {
                    val swipe = json.decodeFromString<ControlSwipe>(jsonStr)
                    MessageValidator.validateSwipe(swipe)
                    accessibilityService.injectSwipe(
                        swipe.startXRatio,
                        swipe.startYRatio,
                        swipe.endXRatio,
                        swipe.endYRatio,
                        swipe.durationMs
                    )
                }
                FrameConstants.TYPE_CONTROL_GLOBAL_ACTION -> {
                    val globalAction = json.decodeFromString<ControlGlobalAction>(jsonStr)
                    MessageValidator.validateGlobalAction(globalAction)
                    accessibilityService.injectGlobalAction(globalAction.action)
                }
                FrameConstants.TYPE_CONTROL_TEXT -> {
                    val textMsg = json.decodeFromString<ControlText>(jsonStr)
                    MessageValidator.validateText(textMsg)
                    accessibilityService.injectText(textMsg.text)
                }
                FrameConstants.TYPE_CONTROL_KEY -> {
                    val keyMsg = json.decodeFromString<ControlKey>(jsonStr)
                    MessageValidator.validateKey(keyMsg)
                    accessibilityService.injectKey(keyMsg.keyCode)
                }
                else -> {
                    android.util.Log.w("AgentService", "Unknown control command type: $type")
                }
            }
        } catch (e: IllegalArgumentException) {
            android.util.Log.w("AgentService", "Invalid control command payload (type=$type): ${e.message}")
        } catch (e: Exception) {
            android.util.Log.w("AgentService", "Failed to process control command (type=$type): ${e.message}")
        }
    }

    private suspend fun handleScreenControl(session: AuthenticatedSessionManager, payload: ByteArray) {
        val jsonStr = String(payload, Charsets.UTF_8)
        val ctrl = try {
            json.decodeFromString<ScreenStreamControl>(jsonStr).also {
                MessageValidator.validateScreenStreamControl(it)
            }
        } catch (e: Exception) {
            android.util.Log.w("AgentService", "Invalid ScreenStreamControl payload: ${e.message}")
            return
        }

        if (!ctrl.start) {
            android.util.Log.i("AgentService", "Stopping screen stream on Controller request.")
            stopScreenStreaming()
            return
        }

        stopScreenStreaming()

        val existingProjection = activeMediaProjection
        val resultCode = mediaProjectionResultCode
        val resultData = mediaProjectionData
        if (existingProjection == null && (resultCode == null || resultData == null)) {
            android.util.Log.w("AgentService", "Cannot start screen stream: MediaProjection permission not granted.")
            return
        }

        try {
            upgradeForegroundServiceForMediaProjection()
            val projection = existingProjection ?: run {
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                manager.getMediaProjection(resultCode!!, Intent(resultData!!)).also {
                    activeMediaProjection = it
                }
            }

            val encoder = ScreenStreamEncoder(
                context = applicationContext,
                mediaProjection = projection,
                session = session,
                scope = serviceScope,
                maxFps = ctrl.maxFps,
                bitrateBps = ctrl.bitrateBps,
                scale = ctrl.scale,
                onProjectionStopped = {
                    activeMediaProjection = null
                    activeScreenEncoder = null
                    clearMediaProjectionPermission()
                    startForegroundConnectedDevice("Agent listening for connections...")
                }
            )
            activeScreenEncoder = encoder
            encoder.start()
        } catch (e: Exception) {
            android.util.Log.e("AgentService", "Failed starting screen stream: ${e.message}", e)
            stopScreenStreaming()
            try { activeMediaProjection?.stop() } catch (_: Exception) {}
            activeMediaProjection = null
            clearMediaProjectionPermission()
        }
    }

    private fun stopScreenStreaming() {
        activeScreenEncoder?.stop()
        activeScreenEncoder = null
        startForegroundConnectedDevice("Agent listening for connections...")
    }

    private fun startForegroundConnectedDevice(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun upgradeForegroundServiceForMediaProjection() {
        val notification = buildNotification("Agent screen streaming active")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Remote Control Agent Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Runs background secure agent listener"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Private Remote Agent")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopScreenStreaming()
        closePendingRelaySocket()
        _relayState.value = RelayConnectionState.DISABLED
        try { activeMediaProjection?.stop() } catch (_: Exception) {}
        activeMediaProjection = null
        nsdAdvertiser.stopAdvertising()
        tcpServer.stop()
        serviceScope.cancel()
        _serviceState.value = AgentServiceState.STOPPED
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
