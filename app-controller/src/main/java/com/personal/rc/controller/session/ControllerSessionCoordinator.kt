package com.personal.rc.controller.session

import android.content.Context
import android.util.Base64
import com.personal.rc.crypto.ec.Ed25519Signer
import com.personal.rc.network.discovery.DiscoveredAgent
import com.personal.rc.network.discovery.NsdDiscovery
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.network.session.ControllerPairingCoordinator
import com.personal.rc.network.socket.SecureTcpClient
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.storage.TrustStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) {
    val trustStore = TrustStore(context)
    private val nsdDiscovery = NsdDiscovery(context)
    private val tcpClient = SecureTcpClient()
    private val pairingCoordinator = ControllerPairingCoordinator(trustStore)

    private val _controllerState = MutableStateFlow(ControllerState.DISCONNECTED)
    val controllerState = _controllerState.asStateFlow()

    private val _discoveredAgent = MutableStateFlow<DiscoveredAgent?>(null)
    val discoveredAgent = _discoveredAgent.asStateFlow()

    private val _activeSasCode = MutableStateFlow<String?>(null)
    val activeSasCode = _activeSasCode.asStateFlow()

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

    fun connectSession() {
        val agent = _discoveredAgent.value ?: return
        if (!trustStore.isPaired()) {
            android.util.Log.w("ControllerCoordinator", "Cannot connect session: device is not paired.")
            return
        }

        sessionJob?.cancel()
        sessionJob = scope.launch {
            var session: AuthenticatedSessionManager? = null
            var heartbeatJob: Job? = null
            var watchdogJob: Job? = null

            try {
                android.util.Log.i("ControllerCoordinator", "Connecting TCP socket to Agent at ${agent.host.hostAddress}:${agent.port}...")
                val socket = tcpClient.connect(agent.host.hostAddress ?: "127.0.0.1", agent.port)
                val activeSessionMgr = AuthenticatedSessionManager(socket, trustStore)
                session = activeSessionMgr

                val authSuccess = activeSessionMgr.initiateControllerSession()
                if (!authSuccess) {
                    android.util.Log.w("ControllerCoordinator", "Mutual authentication handshake failed.")
                    activeSessionMgr.close("Handshake failed")
                    _controllerState.value = ControllerState.DISCONNECTED
                    return@launch
                }

                activeSession = activeSessionMgr
                _controllerState.value = ControllerState.SESSION_CONNECTED
                android.util.Log.i("ControllerCoordinator", "Session ESTABLISHED. Starting heartbeat and reader loops.")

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
                                val pong = json.decodeFromString<com.personal.rc.protocol.model.HeartbeatPong>(jsonStr)
                                com.personal.rc.protocol.validator.MessageValidator.validateHeartbeatPong(pong)
                                android.util.Log.d("ControllerCoordinator", "Received valid Heartbeat Pong from Agent (echoed timestamp=${pong.echoTimestampMs})")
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
            } finally {
                heartbeatJob?.cancel()
                watchdogJob?.cancel()
                session?.close("Session teardown")
                activeSession = null
                _controllerState.value = ControllerState.DISCONNECTED
                android.util.Log.i("ControllerCoordinator", "Controller session disconnected. State -> DISCONNECTED")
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
        sessionJob?.cancel()
        sessionJob = null
        activeSession?.close("User disconnect")
        activeSession = null
        _controllerState.value = ControllerState.DISCONNECTED
    }
}
