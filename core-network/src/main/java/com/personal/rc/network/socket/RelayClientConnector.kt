package com.personal.rc.network.socket

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket

/**
 * Establishes outbound TCP sockets through the Internet relay server for Agent and Controller,
 * reading only the ASCII relay status line byte-by-byte so protocol framing remains intact.
 */
class RelayClientConnector(
    private val tcpClient: SecureTcpClient = SecureTcpClient()
) {
    companion object {
        private const val TAG = "RelayClientConnector"
        const val DEFAULT_RELAY_PORT = 52443
        const val CONNECT_TIMEOUT_MS = 10_000
        const val CTRL_BRIDGE_TIMEOUT_MS = 15_000
        const val MAX_LINE_LENGTH = 64
        private val TOKEN_REGEX = Regex("^[0-9a-fA-F]{32}$")

        fun isValidToken(token: String): Boolean {
            return TOKEN_REGEX.matches(token.trim())
        }
    }

    /**
     * Connects as an Agent, registers AGENT:<token>\n, and suspends until the relay bridges a
     * Controller and replies with "OK\n".
     */
    suspend fun connectAsAgentAndWaitForBridge(
        host: String,
        port: Int = DEFAULT_RELAY_PORT,
        token: String,
        onSocketRegistered: (Socket) -> Unit = {}
    ): Socket = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        val cleanToken = token.trim().lowercase()
        require(cleanHost.isNotEmpty()) { "Relay host cannot be empty" }
        require(port in 1..65535) { "Invalid relay port: $port" }
        require(isValidToken(cleanToken)) { "Relay token must be 32 hex characters" }

        val socket = tcpClient.connect(
            host = cleanHost,
            port = port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            soTimeoutMs = 0
        )

        try {
            val regLine = "AGENT:$cleanToken\n".toByteArray(Charsets.US_ASCII)
            val out = socket.getOutputStream()
            out.write(regLine)
            out.flush()

            onSocketRegistered(socket)
            Log.i(TAG, "Agent registered on relay $cleanHost:$port, waiting for Controller bridge...")

            val response = readAsciiLine(socket.getInputStream())
            if (response == "OK") {
                socket.soTimeout = 0
                Log.i(TAG, "Relay bridged Agent with Controller.")
                return@withContext socket
            }
            throw IOException("Unexpected relay response: $response")
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {}
            throw e
        }
    }

    /**
     * Connects as a Controller, sends CTRL:<token>\n, and returns the bridged Socket once "OK\n"
     * is received.
     */
    suspend fun connectAsController(
        host: String,
        port: Int = DEFAULT_RELAY_PORT,
        token: String
    ): Socket = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        val cleanToken = token.trim().lowercase()
        require(cleanHost.isNotEmpty()) { "Relay host cannot be empty" }
        require(port in 1..65535) { "Invalid relay port: $port" }
        require(isValidToken(cleanToken)) { "Relay token must be 32 hex characters" }

        val socket = tcpClient.connect(
            host = cleanHost,
            port = port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            soTimeoutMs = CTRL_BRIDGE_TIMEOUT_MS
        )

        try {
            val regLine = "CTRL:$cleanToken\n".toByteArray(Charsets.US_ASCII)
            val out = socket.getOutputStream()
            out.write(regLine)
            out.flush()

            val response = readAsciiLine(socket.getInputStream())
            when (response) {
                "OK" -> {
                    socket.soTimeout = 0
                    Log.i(TAG, "Controller bridged through relay $cleanHost:$port.")
                    return@withContext socket
                }
                "ERR_OFFLINE" -> throw IOException("Agent is offline on relay")
                else -> throw IOException("Unexpected relay response: $response")
            }
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {}
            throw e
        }
    }

    /**
     * Reads exactly one '\n'-terminated ASCII line byte-by-byte without buffering ahead.
     */
    private fun readAsciiLine(inputStream: InputStream): String {
        val buffer = ByteArrayOutputStream(32)
        while (true) {
            val nextByte = inputStream.read()
            if (nextByte == -1) {
                throw EOFException("Relay closed connection before sending handshake status")
            }
            if (nextByte == '\n'.code) {
                break
            }
            if (nextByte != '\r'.code) {
                if (buffer.size() >= MAX_LINE_LENGTH) {
                    throw IOException("Relay response line exceeded max length")
                }
                buffer.write(nextByte)
            }
        }
        return buffer.toString(Charsets.US_ASCII.name())
    }
}
