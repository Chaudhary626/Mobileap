package com.personal.rc.network.vault

import com.personal.rc.network.socket.SecureTcpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.Socket

data class VaultFileEntry(
    val name: String,
    val size: Long,
    val mtime: Long
)

class VaultPushStream(
    private val socket: Socket,
    private val outputStream: OutputStream
) : Closeable {

    fun write(data: ByteArray) {
        outputStream.write(data)
    }

    fun flush() {
        outputStream.flush()
    }

    override fun close() {
        try {
            outputStream.flush()
        } catch (_: Exception) {}
        try {
            socket.close()
        } catch (_: Exception) {}
    }
}

/**
 * Lightweight client for the VPS Relay Vault commands over TCP port 52443:
 *  - VAULT_PUSH:<token>:<filename>\n
 *  - VAULT_LIST:<token>\n
 *  - VAULT_GET:<token>:<filename>\n
 *  - VAULT_DEL:<token>:<filename>\n
 */
object VaultRelayClient {

    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val IO_TIMEOUT_MS = 15_000
    private const val MAX_LINE_BYTES = 128 * 1024
    private val tcpClient = SecureTcpClient()

    suspend fun openPushStream(
        host: String,
        port: Int,
        token: String,
        filename: String
    ): VaultPushStream = withContext(Dispatchers.IO) {
        val socket = tcpClient.connect(
            host = host,
            port = port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            soTimeoutMs = IO_TIMEOUT_MS
        )
        try {
            val out = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            val cmd = "VAULT_PUSH:${token.trim().lowercase()}:$filename\n"
            out.write(cmd.toByteArray(Charsets.US_ASCII))
            out.flush()

            val reply = readAsciiLine(socket.getInputStream())
            if (reply != "OK") {
                throw IOException("Vault push rejected by relay ($reply)")
            }
            VaultPushStream(socket, out)
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw e
        }
    }

    suspend fun listFiles(
        host: String,
        port: Int,
        token: String
    ): List<VaultFileEntry> = withContext(Dispatchers.IO) {
        val socket = tcpClient.connect(
            host = host,
            port = port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            soTimeoutMs = IO_TIMEOUT_MS
        )
        try {
            val out = socket.getOutputStream()
            val cmd = "VAULT_LIST:${token.trim().lowercase()}\n"
            out.write(cmd.toByteArray(Charsets.US_ASCII))
            out.flush()

            val jsonLine = readAsciiLine(socket.getInputStream())
            if (jsonLine.startsWith("ERR_")) {
                throw IOException("Vault list failed ($jsonLine)")
            }
            val array = JSONArray(jsonLine)
            val list = ArrayList<VaultFileEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                list.add(
                    VaultFileEntry(
                        name = obj.getString("name"),
                        size = obj.getLong("size"),
                        mtime = obj.optLong("mtime", 0L)
                    )
                )
            }
            list
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    suspend fun downloadFile(
        host: String,
        port: Int,
        token: String,
        filename: String,
        consumer: suspend (InputStream) -> Unit
    ) = withContext(Dispatchers.IO) {
        val socket = tcpClient.connect(
            host = host,
            port = port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            soTimeoutMs = IO_TIMEOUT_MS
        )
        try {
            val out = socket.getOutputStream()
            val cmd = "VAULT_GET:${token.trim().lowercase()}:$filename\n"
            out.write(cmd.toByteArray(Charsets.US_ASCII))
            out.flush()

            val pushback = PushbackInputStream(socket.getInputStream(), 16)
            val prefix = ByteArray(4)
            val prefixLen = VaultCrypto.readFullyOrNull(pushback, prefix)
            if (prefixLen == 0) {
                throw IOException("Empty response from vault get for $filename")
            }
            val prefixText = String(prefix, 0, prefixLen, Charsets.US_ASCII)
            if (prefixText.startsWith("ERR_")) {
                val tail = readAsciiLine(pushback)
                throw IOException("Vault get failed ($prefixText$tail)")
            }
            pushback.unread(prefix, 0, prefixLen)
            consumer(pushback)
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    suspend fun deleteFile(
        host: String,
        port: Int,
        token: String,
        filename: String
    ): Boolean = withContext(Dispatchers.IO) {
        val socket = tcpClient.connect(
            host = host,
            port = port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            soTimeoutMs = IO_TIMEOUT_MS
        )
        try {
            val out = socket.getOutputStream()
            val cmd = "VAULT_DEL:${token.trim().lowercase()}:$filename\n"
            out.write(cmd.toByteArray(Charsets.US_ASCII))
            out.flush()
            val reply = readAsciiLine(socket.getInputStream())
            reply == "OK"
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun readAsciiLine(input: InputStream): String {
        val buffer = ByteArrayOutputStream(128)
        while (buffer.size() < MAX_LINE_BYTES) {
            val next = input.read()
            if (next == -1) {
                break
            }
            if (next == '\n'.code) {
                return buffer.toString(Charsets.UTF_8.name()).trimEnd('\r')
            }
            buffer.write(next)
        }
        return buffer.toString(Charsets.UTF_8.name()).trimEnd('\r')
    }
}
