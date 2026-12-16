package com.personal.rc.agent.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.personal.rc.agent.audio.MicAudioCapturer
import com.personal.rc.agent.input.RemoteAccessibilityService
import com.personal.rc.agent.screen.LiveSessionFrameSink
import com.personal.rc.agent.screen.ScreenStreamEncoder
import com.personal.rc.agent.screen.VaultPushFrameSink
import com.personal.rc.network.discovery.NsdAdvertiser
import com.personal.rc.network.session.AgentPairingCoordinator
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.network.socket.RelayClientConnector
import com.personal.rc.network.socket.SecureTcpServer
import com.personal.rc.network.vault.VaultCrypto
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.AudioControlMessage
import com.personal.rc.protocol.model.ControlGlobalAction
import com.personal.rc.protocol.model.ControlKey
import com.personal.rc.protocol.model.ControlModeMessage
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.RecordingStateMessage
import com.personal.rc.protocol.model.RevokeCastMessage
import com.personal.rc.protocol.model.ScreenStreamControl
import com.personal.rc.protocol.model.TransportErrorMessage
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

        const val ACTION_INIT_MEDIA_PROJECTION = "com.personal.rc.agent.action.INIT_MEDIA_PROJECTION"
        const val ACTION_REVOKE_MEDIA_PROJECTION = "com.personal.rc.agent.action.REVOKE_MEDIA_PROJECTION"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private val _serviceState = MutableStateFlow(AgentServiceState.STOPPED)
        val serviceState = _serviceState.asStateFlow()

        private val _activeSasCode = MutableStateFlow<String?>(null)
        val activeSasCode = _activeSasCode.asStateFlow()

        private var sasConfirmationCallback: ((Boolean) -> Unit)? = null

        private val _isScreenCaptureGranted = MutableStateFlow(false)
        val isScreenCaptureGranted = _isScreenCaptureGranted.asStateFlow()

        private val _relayState = MutableStateFlow(RelayConnectionState.DISABLED)
        val relayState = _relayState.asStateFlow()

        private val _relayErrorMessage = MutableStateFlow<String?>(null)
        val relayErrorMessage = _relayErrorMessage.asStateFlow()

        private val _vaultFailoverActive = MutableStateFlow(false)
        val vaultFailoverActive = _vaultFailoverActive.asStateFlow()

        private val _isRemoteRecordingActive = MutableStateFlow(false)
        val isRemoteRecordingActive = _isRemoteRecordingActive.asStateFlow()

        fun grantMediaProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context.applicationContext, AgentForegroundService::class.java).apply {
                action = ACTION_INIT_MEDIA_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, Intent(data))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.applicationContext.startForegroundService(intent)
            } else {
                context.applicationContext.startService(intent)
            }
        }

        fun revokeMediaProjection(context: Context) {
            val intent = Intent(context.applicationContext, AgentForegroundService::class.java).apply {
                action = ACTION_REVOKE_MEDIA_PROJECTION
            }
            try {
                context.applicationContext.startService(intent)
            } catch (_: Exception) {
                _isScreenCaptureGranted.value = false
            }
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
    private var activeProjectionCallback: MediaProjection.Callback? = null

    @Volatile
    private var activeScreenEncoder: ScreenStreamEncoder? = null

    @Volatile
    private var activeMicCapturer: MicAudioCapturer? = null

    @Volatile
    private var isControlAllowed: Boolean = true

    @Volatile
    private var lastGuardTriggerMs: Long = 0L

    private var guardReceiverRegistered = false
    private val guardBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_USER_PRESENT -> onGuardTrigger("unlock")
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> onGuardTrigger("usb_otg")
                Intent.ACTION_SCREEN_OFF -> {
                    if (_vaultFailoverActive.value &&
                        _serviceState.value != AgentServiceState.SESSION_ACTIVE &&
                        !_isRemoteRecordingActive.value
                    ) {
                        android.util.Log.i("AgentService", "Screen off during Guard Mode vault stream -> stopping capture cleanly.")
                        stopScreenStreaming()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        trustStore = TrustStore(applicationContext)
        nsdAdvertiser = NsdAdvertiser(applicationContext)
        pairingCoordinator = AgentPairingCoordinator(trustStore)
        tcpServer = SecureTcpServer()

        createNotificationChannel()
        startForegroundConnectedDevice("Agent listening for connections...")
        registerGuardTriggers()
        startAgent()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_INIT_MEDIA_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Int.MIN_VALUE && resultData != null) {
                    initializeLiveMediaProjection(resultCode, resultData)
                } else {
                    android.util.Log.w("AgentService", "Received ACTION_INIT_MEDIA_PROJECTION with missing extras.")
                }
            }
            ACTION_REVOKE_MEDIA_PROJECTION -> {
                revokeMediaProjection("Explicitly revoked by user")
            }
        }
        return START_STICKY
    }

    /**
     * Public method to immediately kill any active screen stream, stop & release the live
     * MediaProjection token, reset capture state to Not Granted, and update UI flows.
     */
    fun revokeMediaProjection(reason: String = "Revoked by user") {
        releaseActiveMediaProjection(reason)
    }

    private fun initializeLiveMediaProjection(resultCode: Int, data: Intent) {
        releaseActiveMediaProjection("Replacing previous MediaProjection grant")
        try {
            refreshForegroundNotification("Screen capture authorized", forceMediaProjectionType = true)
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = manager.getMediaProjection(resultCode, Intent(data))
            if (projection == null) {
                android.util.Log.e("AgentService", "getMediaProjection returned null.")
                _isScreenCaptureGranted.value = false
                refreshForegroundNotification("Agent listening for connections...")
                return
            }

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (activeMediaProjection === projection) {
                        android.util.Log.w("AgentService", "System revoked active MediaProjection via Callback.onStop().")
                        activeProjectionCallback = null
                        activeMediaProjection = null
                        _isScreenCaptureGranted.value = false
                        stopScreenStreaming()
                    }
                }
            }
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            activeProjectionCallback = callback
            activeMediaProjection = projection
            _isScreenCaptureGranted.value = true
            refreshForegroundNotification("Agent listening (Screen Capture Ready)")
            android.util.Log.i("AgentService", "Initialized and retained live MediaProjection instance.")
        } catch (e: Exception) {
            android.util.Log.e("AgentService", "Failed initializing MediaProjection: ${e.message}", e)
            activeProjectionCallback = null
            activeMediaProjection = null
            _isScreenCaptureGranted.value = false
            refreshForegroundNotification("Agent listening for connections...")
        }
    }

    private fun releaseActiveMediaProjection(reason: String) {
        _isRemoteRecordingActive.value = false
        stopScreenStreaming()
        val projection = activeMediaProjection
        val callback = activeProjectionCallback
        activeMediaProjection = null
        activeProjectionCallback = null
        if (projection != null && callback != null) {
            try {
                projection.unregisterCallback(callback)
            } catch (_: Exception) {}
        }
        if (projection != null) {
            try {
                projection.stop()
            } catch (_: Exception) {}
            android.util.Log.i("AgentService", "Released MediaProjection: $reason")
        }
        _isScreenCaptureGranted.value = false
        refreshForegroundNotification("Agent listening for connections...")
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
            var cleanSessionClose = false
            try {
                val authSuccess = session.respondAgentSession()
                if (authSuccess) {
                    isControlAllowed = true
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
                                            cleanSessionClose = true
                                            _isRemoteRecordingActive.value = false
                                            stopMicCapture()
                                            releaseActiveMediaProjection("Emergency Kill Switch Activated")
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
                                when (header.type) {
                                    FrameConstants.TYPE_SCREEN_CONTROL -> handleScreenControl(session, payload)
                                    FrameConstants.TYPE_RECORDING_STATE -> handleRecordingState(payload)
                                    FrameConstants.TYPE_REVOKE_CAST -> handleRevokeCast(payload)
                                }
                            }
                            FrameConstants.CATEGORY_AUDIO -> {
                                if (header.type == FrameConstants.TYPE_AUDIO_CONTROL) {
                                    handleAudioControl(session, payload)
                                }
                            }
                            FrameConstants.CATEGORY_CLOSE -> {
                                android.util.Log.i("AgentService", "Received SessionClose message from Controller. Closing session.")
                                cleanSessionClose = true
                                _isRemoteRecordingActive.value = false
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
                watchdogJob?.cancel()
                stopMicCapture()
                isControlAllowed = true
                session.close("Session loop ended")
                val nextState = if (trustStore.isPaired()) AgentServiceState.READY_PAIRED else AgentServiceState.PAIRING_MODE
                _serviceState.value = nextState

                val shouldFailoverToVault = !cleanSessionClose &&
                    _isRemoteRecordingActive.value &&
                    trustStore.isPaired() &&
                    activeScreenEncoder != null

                if (shouldFailoverToVault) {
                    val switched = switchActiveEncoderToVault("failover")
                    if (!switched) {
                        stopScreenStreaming()
                    }
                } else if (!_vaultFailoverActive.value) {
                    stopScreenStreaming()
                }
                android.util.Log.i("AgentService", "Agent session teardown complete. State -> $nextState (vaultFailover=${_vaultFailoverActive.value})")
            }
        }
    }

    private fun handleControlFrame(type: Byte, payload: ByteArray) {
        val jsonStr = String(payload, Charsets.UTF_8)
        if (type == FrameConstants.TYPE_CONTROL_MODE) {
            try {
                val mode = json.decodeFromString<ControlModeMessage>(jsonStr)
                isControlAllowed = mode.enabled
                android.util.Log.i("AgentService", "Remote control lock updated -> enabled=$isControlAllowed")
            } catch (e: Exception) {
                android.util.Log.w("AgentService", "Invalid ControlModeMessage payload: ${e.message}")
            }
            return
        }

        if (!isControlAllowed) {
            android.util.Log.d("AgentService", "Dropped control command type=$type: View-Only mode active")
            return
        }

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
            _isRemoteRecordingActive.value = false
            stopScreenStreaming()
            return
        }

        val runningEncoder = activeScreenEncoder
        if (runningEncoder != null) {
            val existingSink = runningEncoder.currentSinkRef()
            if (existingSink is LiveSessionFrameSink && existingSink.session === session) {
                android.util.Log.d("AgentService", "ScreenStreamEncoder already bound to active session -> triggering IDR keyframe refresh.")
                runningEncoder.requestKeyFrame()
                return
            }
            android.util.Log.i("AgentService", "Reusing active ScreenStreamEncoder -> swapping to LiveSessionFrameSink.")
            _vaultFailoverActive.value = false
            upgradeForegroundServiceForMediaProjection("Agent screen streaming active")
            runningEncoder.switchSink(LiveSessionFrameSink(session, serviceScope))
            return
        }

        val projection = activeMediaProjection
        if (projection == null) {
            android.util.Log.w("AgentService", "Cannot start screen stream: MediaProjection not authorized.")
            _isScreenCaptureGranted.value = false
            return
        }

        try {
            refreshForegroundNotification("Agent screen streaming active", forceMediaProjectionType = true)
            _vaultFailoverActive.value = false
            val encoder = ScreenStreamEncoder(
                context = applicationContext,
                mediaProjection = projection,
                currentSink = LiveSessionFrameSink(session, serviceScope),
                scope = serviceScope,
                maxFps = ctrl.maxFps,
                bitrateBps = ctrl.bitrateBps,
                scale = ctrl.scale
            )
            activeScreenEncoder = encoder
            encoder.start()
        } catch (e: Exception) {
            android.util.Log.e(
                "AgentService",
                "ScreenStreamEncoder / VirtualDisplay error (keeping MediaProjection alive): ${e.message}",
                e
            )
            stopScreenStreaming()
        }
    }

    private fun handleAudioControl(session: AuthenticatedSessionManager, payload: ByteArray) {
        val ctrl = try {
            json.decodeFromString<AudioControlMessage>(String(payload, Charsets.UTF_8)).also {
                MessageValidator.validateAudioControl(it)
            }
        } catch (e: Exception) {
            android.util.Log.w("AgentService", "Invalid AudioControlMessage payload: ${e.message}")
            return
        }

        if (!ctrl.enabled) {
            stopMicCapture()
            return
        }

        stopMicCapture()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val errMsg = "RECORD_AUDIO permission not granted on Agent phone"
            android.util.Log.w("AgentService", "Ignoring AudioControl(enabled=true): $errMsg")
            sendTransportError(session, errMsg)
            return
        }

        val capturer = MicAudioCapturer(
            context = applicationContext,
            session = session,
            scope = serviceScope,
            sampleRateHz = ctrl.sampleRateHz
        )
        activeMicCapturer = capturer
        refreshForegroundNotification("Agent microphone audio streaming active")
        if (!capturer.start()) {
            val errMsg = capturer.lastErrorMessage ?: "Agent microphone failed to start"
            stopMicCapture()
            sendTransportError(session, errMsg)
        }
    }

    private fun sendTransportError(session: AuthenticatedSessionManager, message: String) {
        serviceScope.launch {
            try {
                if (session.isEstablished) {
                    session.sendMessage(
                        category = FrameConstants.CATEGORY_AUTH,
                        type = FrameConstants.TYPE_TRANSPORT_ERROR,
                        message = TransportErrorMessage(
                            errorCode = FrameConstants.ERR_CODE_INVALID_STATE,
                            description = message
                        )
                    )
                }
            } catch (e: Exception) {
                android.util.Log.w("AgentService", "Failed sending TransportErrorMessage: ${e.message}")
            }
        }
    }

    private fun stopMicCapture() {
        val capturer = activeMicCapturer ?: return
        activeMicCapturer = null
        capturer.stop()
        refreshForegroundNotification(
            if (activeScreenEncoder != null) "Agent screen streaming active" else "Agent listening for connections..."
        )
    }

    private fun handleRevokeCast(payload: ByteArray) {
        val reason = try {
            json.decodeFromString<RevokeCastMessage>(String(payload, Charsets.UTF_8)).reason
        } catch (_: Exception) {
            "Remote Controller killed Cast"
        }
        android.util.Log.i("AgentService", "Received TYPE_REVOKE_CAST -> revoking MediaProjection ($reason)")
        revokeMediaProjection("Remote Kill Cast: $reason")
    }

    private fun handleRecordingState(payload: ByteArray) {
        try {
            val state = json.decodeFromString<RecordingStateMessage>(String(payload, Charsets.UTF_8))
            _isRemoteRecordingActive.value = state.enabled
            android.util.Log.i("AgentService", "Updated remote recording flag -> ${state.enabled}")
        } catch (e: Exception) {
            android.util.Log.w("AgentService", "Invalid RecordingStateMessage payload: ${e.message}")
        }
    }

    private fun switchActiveEncoderToVault(prefix: String): Boolean {
        val encoder = activeScreenEncoder ?: return false
        val vaultSink = createVaultSink(prefix) ?: return false
        _vaultFailoverActive.value = true
        upgradeForegroundServiceForMediaProjection("Encrypted VPS Vault streaming active")
        encoder.switchSink(vaultSink)
        android.util.Log.i("AgentService", "Switched encoder in-memory to VPS Vault failover ($prefix).")
        return true
    }

    private fun createVaultSink(prefix: String): VaultPushFrameSink? {
        val relayHost = trustStore.getRelayHost()
        val relayPort = trustStore.getRelayPort()
        val relayToken = trustStore.getRelayToken()
        val localId = trustStore.getLocalIdentity()
        val peerPub = trustStore.getPinnedPeerPublicKey()

        if (relayHost.isBlank() || !RelayClientConnector.isValidToken(relayToken) ||
            localId == null || peerPub == null
        ) {
            android.util.Log.w("AgentService", "Cannot open VaultPushFrameSink: relay or pairing keys missing.")
            return null
        }

        val masterKey = VaultCrypto.deriveMasterVaultKey(
            localPublicKey = localId.publicKey,
            peerPublicKey = peerPub,
            relayToken = relayToken
        )
        val filename = "${prefix}_${System.currentTimeMillis()}.rcvault"
        return VaultPushFrameSink(
            relayHost = relayHost,
            relayPort = relayPort,
            relayToken = relayToken,
            masterVaultKey = masterKey,
            filename = filename,
            onBroken = { reason ->
                android.util.Log.w("AgentService", "VaultPushFrameSink broken ($reason)")
                _vaultFailoverActive.value = false
                if (_serviceState.value != AgentServiceState.SESSION_ACTIVE) {
                    stopScreenStreaming()
                }
            }
        )
    }

    private fun onGuardTrigger(reason: String) {
        if (!trustStore.isGuardModeEnabled() || !trustStore.isPaired()) return
        if (_serviceState.value == AgentServiceState.SESSION_ACTIVE || _vaultFailoverActive.value) return

        val now = System.currentTimeMillis()
        if (now - lastGuardTriggerMs < 10_000L) return
        lastGuardTriggerMs = now

        val projection = activeMediaProjection
        if (projection == null) {
            android.util.Log.d("AgentService", "Guard Mode ($reason) skipped: Screen Capture permission not granted.")
            return
        }

        serviceScope.launch {
            if (_serviceState.value == AgentServiceState.SESSION_ACTIVE || _vaultFailoverActive.value) return@launch
            val vaultSink = createVaultSink("guard") ?: return@launch
            try {
                refreshForegroundNotification("Guard Mode encrypted VPS Vault capture", forceMediaProjectionType = true)
                _vaultFailoverActive.value = true
                val encoder = ScreenStreamEncoder(
                    context = applicationContext,
                    mediaProjection = projection,
                    currentSink = vaultSink,
                    scope = serviceScope
                )
                activeScreenEncoder = encoder
                encoder.start()
                android.util.Log.i("AgentService", "Guard Mode triggered ($reason) -> streaming directly to VPS Vault.")
            } catch (e: Exception) {
                android.util.Log.w("AgentService", "Guard Mode capture start failed (keeping MediaProjection alive): ${e.message}", e)
                vaultSink.close()
                _vaultFailoverActive.value = false
                stopScreenStreaming()
            }
        }
    }

    private fun registerGuardTriggers() {
        RemoteAccessibilityService.onAppWindowOpened = { pkg ->
            if (pkg != packageName) {
                onGuardTrigger("app:$pkg")
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(guardBroadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(guardBroadcastReceiver, filter)
        }
        guardReceiverRegistered = true
    }

    private fun unregisterGuardTriggers() {
        RemoteAccessibilityService.onAppWindowOpened = null
        if (guardReceiverRegistered) {
            guardReceiverRegistered = false
            try {
                unregisterReceiver(guardBroadcastReceiver)
            } catch (_: Exception) {}
        }
    }

    private fun stopScreenStreaming() {
        _vaultFailoverActive.value = false
        activeScreenEncoder?.stop()
        activeScreenEncoder = null
        startForegroundConnectedDevice("Agent listening for connections...")
    }

    private fun startForegroundConnectedDevice(text: String) {
        refreshForegroundNotification(text)
    }

    private fun upgradeForegroundServiceForMediaProjection(text: String = "Agent screen streaming active") {
        refreshForegroundNotification(text)
    }

    private fun refreshForegroundNotification(text: String, forceMediaProjectionType: Boolean = false) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (forceMediaProjectionType || activeMediaProjection != null || activeScreenEncoder != null) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                activeMicCapturer != null &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, types)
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
        unregisterGuardTriggers()
        _isRemoteRecordingActive.value = false
        stopMicCapture()
        releaseActiveMediaProjection("AgentForegroundService destroyed")
        closePendingRelaySocket()
        _relayState.value = RelayConnectionState.DISABLED
        nsdAdvertiser.stopAdvertising()
        tcpServer.stop()
        serviceScope.cancel()
        _serviceState.value = AgentServiceState.STOPPED
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
