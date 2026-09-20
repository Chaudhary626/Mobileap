package com.personal.rc.network.socket

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-performance, rate-limited TCP server running on the Agent device.
 */
class SecureTcpServer(
    private val port: Int = DEFAULT_PORT,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) {
    companion object {
        const val DEFAULT_PORT = 52443
        private const val TAG = "SecureTcpServer"
        private const val MAX_FAILED_ATTEMPTS_PER_WINDOW = 5
        private const val RATE_LIMIT_WINDOW_MS = 60_000L
    }

    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private val isRunning = AtomicBoolean(false)

    // Rate limiting map: Remote IP -> (count, windowStartMs)
    private val rateLimitMap = ConcurrentHashMap<String, Pair<Int, Long>>()

    fun start(onClientConnected: suspend (Socket) -> Unit) {
        if (isRunning.getAndSet(true)) return

        serverJob = scope.launch {
            try {
                val server = ServerSocket(port).apply {
                    reuseAddress = true
                }
                serverSocket = server
                Log.i(TAG, "SecureTcpServer started listening on port $port")

                while (isActive && isRunning.get()) {
                    val clientSocket = server.accept()
                    clientSocket.tcpNoDelay = true
                    clientSocket.soTimeout = 30_000 // 30s read timeout
                    clientSocket.keepAlive = true

                    val remoteIp = clientSocket.inetAddress.hostAddress ?: "unknown"
                    if (isRateLimited(remoteIp)) {
                        Log.w(TAG, "Rejected incoming connection from rate-limited IP: $remoteIp")
                        try { clientSocket.close() } catch (_: Exception) {}
                        continue
                    }

                    launch {
                        try {
                            onClientConnected(clientSocket)
                        } catch (e: Exception) {
                            Log.e(TAG, "Error handling client connection from $remoteIp", e)
                            recordFailedAttempt(remoteIp)
                        } finally {
                            try { clientSocket.close() } catch (_: Exception) {}
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    Log.e(TAG, "Server socket exception", e)
                }
            } finally {
                stop()
            }
        }
    }

    private fun isRateLimited(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val entry = rateLimitMap[ip] ?: return false
        if (now - entry.second > RATE_LIMIT_WINDOW_MS) {
            rateLimitMap.remove(ip)
            return false
        }
        return entry.first >= MAX_FAILED_ATTEMPTS_PER_WINDOW
    }

    fun recordFailedAttempt(ip: String) {
        val now = System.currentTimeMillis()
        rateLimitMap.compute(ip) { _, existing ->
            if (existing == null || (now - existing.second > RATE_LIMIT_WINDOW_MS)) {
                Pair(1, now)
            } else {
                Pair(existing.first + 1, existing.second)
            }
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing server socket", e)
        }
        serverJob?.cancel()
        serverSocket = null
        serverJob = null
        Log.i(TAG, "SecureTcpServer stopped")
    }
}
