package com.personal.rc.agent.screen

import android.util.Log
import com.personal.rc.network.vault.VaultChunkEncryptor
import com.personal.rc.network.vault.VaultCrypto
import com.personal.rc.network.vault.VaultFileHeader
import com.personal.rc.network.vault.VaultPushStream
import com.personal.rc.network.vault.VaultRelayClient
import com.personal.rc.protocol.model.ScreenConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-memory encrypted VPS Vault streaming sink.
 * Never touches local Android storage; encrypts every H.264 chunk in RAM using ChaCha20-Poly1305
 * and streams directly into the VPS relay's VAULT_PUSH socket.
 */
class VaultPushFrameSink(
    private val relayHost: String,
    private val relayPort: Int,
    private val relayToken: String,
    private val masterVaultKey: ByteArray,
    private val filename: String,
    private val onBroken: (String) -> Unit = {}
) : EncodedFrameSink {

    companion object {
        private const val TAG = "VaultPushFrameSink"
    }

    private val closed = AtomicBoolean(false)
    private val writeMutex = Mutex()
    private var pushStream: VaultPushStream? = null
    private var encryptor: VaultChunkEncryptor? = null
    private var lastConfig: ScreenConfig? = null
    private var sentInitialKeyFrame = false

    override val isActive: Boolean
        get() = !closed.get()

    override suspend fun onConfig(config: ScreenConfig) {
        if (closed.get()) return
        writeMutex.withLock {
            if (closed.get()) return
            lastConfig = config
            ensureStreamOpenedLocked(config.width, config.height)
            val jsonBytes = """{"width":${config.width},"height":${config.height},"dpi":${config.dpi},"orientation":${config.orientation}}"""
                .toByteArray(Charsets.UTF_8)
            writeChunkLocked(VaultCrypto.CHUNK_CONFIG, jsonBytes)
        }
    }

    override suspend fun onCodecConfigPacket(packet: ByteArray) {
        if (closed.get()) return
        writeMutex.withLock {
            if (closed.get()) return
            val cfg = lastConfig
            ensureStreamOpenedLocked(cfg?.width ?: 432, cfg?.height ?: 960)
            writeChunkLocked(VaultCrypto.CHUNK_FRAME, packet)
        }
    }

    override suspend fun onVideoFramePacket(
        packet: ByteArray,
        isKeyFrame: Boolean,
        cachedCodecConfig: ByteArray?
    ) {
        if (closed.get()) return
        writeMutex.withLock {
            if (closed.get()) return
            val cfg = lastConfig
            ensureStreamOpenedLocked(cfg?.width ?: 432, cfg?.height ?: 960)

            if (!sentInitialKeyFrame) {
                if (!isKeyFrame) return
                cachedCodecConfig?.let { spsPps ->
                    writeChunkLocked(VaultCrypto.CHUNK_FRAME, spsPps)
                }
                sentInitialKeyFrame = true
            }

            writeChunkLocked(VaultCrypto.CHUNK_FRAME, packet)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            pushStream?.close()
        } catch (_: Exception) {}
        pushStream = null
        encryptor = null
        Log.i(TAG, "Closed VaultPushFrameSink ($filename)")
    }

    private suspend fun ensureStreamOpenedLocked(width: Int, height: Int) {
        if (pushStream != null && encryptor != null) return
        try {
            val fileSalt = VaultCrypto.generateFileSalt()
            val fileKey = VaultCrypto.deriveFileKey(masterVaultKey, fileSalt)
            val stream = VaultRelayClient.openPushStream(relayHost, relayPort, relayToken, filename)
            val header = VaultFileHeader(width = width, height = height, fileSalt = fileSalt)
            stream.write(header.encode())
            stream.flush()
            pushStream = stream
            encryptor = VaultChunkEncryptor(fileKey)
            Log.i(TAG, "Opened in-memory VPS vault upload: $filename (${width}x${height})")
        } catch (e: Exception) {
            Log.w(TAG, "Failed opening VAULT_PUSH stream ($filename): ${e.message}")
            close()
            onBroken(e.message ?: "Vault push connection failed")
        }
    }

    private fun writeChunkLocked(chunkType: Byte, plaintext: ByteArray) {
        val stream = pushStream ?: return
        val enc = encryptor ?: return
        try {
            val chunkBytes = enc.encryptChunk(chunkType, plaintext)
            stream.write(chunkBytes)
            stream.flush()
        } catch (e: Exception) {
            Log.w(TAG, "Failed streaming encrypted vault chunk ($filename): ${e.message}")
            close()
            onBroken(e.message ?: "Vault stream write failed")
        }
    }
}
