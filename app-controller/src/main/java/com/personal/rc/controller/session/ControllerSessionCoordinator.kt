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

    fun startDiscovery() {
        _controllerState.value = ControllerState.SEARCHING_AGENT
        nsdDiscovery.startDiscovery { agent ->
            _discoveredAgent.value = agent
            _controllerState.value = ControllerState.AGENT_FOUND
        }
    }

    fun stopDiscovery() {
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
                    _controllerState.value = ControllerState.AGENT_FOUND
                } else {
                    _controllerState.value = ControllerState.DISCONNECTED
                }
            } catch (e: Exception) {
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
        if (!trustStore.isPaired()) return

        sessionJob?.cancel()
        sessionJob = scope.launch {
            try {
                val socket = tcpClient.connect(agent.host.hostAddress ?: "127.0.0.1", agent.port)
                val session = AuthenticatedSessionManager(socket, trustStore)
                val authSuccess = session.initiateControllerSession()
                if (authSuccess) {
                    activeSession = session
                    _controllerState.value = ControllerState.SESSION_CONNECTED

                    // Launch Heartbeat loop
                    val heartbeatJob = launch {
                        while (isActive && session.isEstablished) {
                            delay(AuthenticatedSessionManager.HEARTBEAT_INTERVAL_MS)
                            try {
                                session.sendHeartbeatPing()
                            } catch (e: Exception) {
                                break
                            }
                        }
                    }

                    // Launch Reader loop
                    try {
                        while (isActive && session.isEstablished) {
                            val (header, payload) = session.readMessage()
                            when (header.category) {
                                FrameConstants.CATEGORY_HEARTBEAT -> {
                                    // Heartbeat pong received and validated
                                }
                                FrameConstants.CATEGORY_CLOSE -> {
                                    break
                                }
                            }
                        }
                    } finally {
                        heartbeatJob.cancel()
                    }
                } else {
                    session.close()
                    _controllerState.value = ControllerState.DISCONNECTED
                }
            } catch (e: Exception) {
                _controllerState.value = ControllerState.DISCONNECTED
            } finally {
                disconnectSession()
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
        activeSession?.close()
        activeSession = null
        sessionJob?.cancel()
        sessionJob = null
        _controllerState.value = ControllerState.DISCONNECTED
    }
}
