package com.personal.rc.network.socket

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * TCP client running on the Controller device to establish connections to the Agent.
 */
class SecureTcpClient {

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val SO_TIMEOUT_MS = 30_000
    }

    suspend fun connect(
        host: String,
        port: Int,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        soTimeoutMs: Int = SO_TIMEOUT_MS
    ): Socket = withContext(Dispatchers.IO) {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.soTimeout = soTimeoutMs
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket
    }
}
