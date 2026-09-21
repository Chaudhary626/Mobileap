package com.personal.rc.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.personal.rc.network.discovery.NsdAdvertiser
import com.personal.rc.network.session.AgentPairingCoordinator
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.network.socket.SecureTcpServer
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.storage.TrustStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class AgentServiceState {
    STOPPED,
    READY_PAIRED,
    PAIRING_MODE,
    SESSION_ACTIVE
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

        fun confirmSas(accepted: Boolean) {
            sasConfirmationCallback?.invoke(accepted)
            sasConfirmationCallback = null
            _activeSasCode.value = null
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var trustStore: TrustStore
    private lateinit var tcpServer: SecureTcpServer
    private lateinit var nsdAdvertiser: NsdAdvertiser
    private lateinit var pairingCoordinator: AgentPairingCoordinator

    override fun onCreate() {
        super.onCreate()
        trustStore = TrustStore(applicationContext)
        nsdAdvertiser = NsdAdvertiser(applicationContext)
        pairingCoordinator = AgentPairingCoordinator(trustStore)
        tcpServer = SecureTcpServer()

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Agent listening for connections..."))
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

        // Start TCP Server
        tcpServer.start { clientSocket ->
            if (!trustStore.isPaired()) {
                // Execute pairing flow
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
                    _serviceState.value = AgentServiceState.READY_PAIRED
                }
            } else {
                // Enforce strict 1-to-1 active session limit
                if (_serviceState.value == AgentServiceState.SESSION_ACTIVE) {
                    android.util.Log.w("AgentService", "Rejecting incoming connection: another session is already active.")
                    try { clientSocket.close() } catch (_: Exception) {}
                    return@start
                }

                // Execute secure session flow
                val session = AuthenticatedSessionManager(clientSocket, trustStore)
                var watchdogJob: kotlinx.coroutines.Job? = null
                try {
                    val authSuccess = session.respondAgentSession()
                    if (authSuccess) {
                        _serviceState.value = AgentServiceState.SESSION_ACTIVE

                        // Launch Heartbeat / Liveness watchdog
                        watchdogJob = serviceScope.launch {
                            while (isActive && session.isEstablished) {
                                kotlinx.coroutines.delay(AuthenticatedSessionManager.HEARTBEAT_INTERVAL_MS)
                                if (session.isLivenessExpired(AuthenticatedSessionManager.HEARTBEAT_TIMEOUT_MS)) {
                                    android.util.Log.w("AgentService", "Session liveness expired! Closing session.")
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
                                        val ping = kotlinx.serialization.json.Json.decodeFromString<com.personal.rc.protocol.model.HeartbeatPing>(jsonStr)
                                        session.sendHeartbeatPong(ping.timestampMs)
                                    }
                                }
                                FrameConstants.CATEGORY_AUTH -> {
                                    if (header.type == FrameConstants.TYPE_REKEY_REQUEST) {
                                        val jsonStr = String(payload, Charsets.UTF_8)
                                        val rekeyReq = kotlinx.serialization.json.Json.decodeFromString<com.personal.rc.protocol.model.RekeyRequest>(jsonStr)
                                        session.handleRekeyRequest(rekeyReq)
                                    }
                                }
                                FrameConstants.CATEGORY_CLOSE -> {
                                    android.util.Log.i("AgentService", "Received SessionClose message. Closing session.")
                                    break
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("AgentService", "Session error: ${e.message}", e)
                    session.close("Session exception: ${e.message}")
                } finally {
                    watchdogJob?.cancel()
                    session.close("Session loop ended")
                    _serviceState.value = if (trustStore.isPaired()) AgentServiceState.READY_PAIRED else AgentServiceState.PAIRING_MODE
                }
            }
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
        nsdAdvertiser.stopAdvertising()
        tcpServer.stop()
        serviceScope.cancel()
        _serviceState.value = AgentServiceState.STOPPED
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
