package com.personal.rc.protocol.model

import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.ByteOrder

@Serializable
sealed interface ProtocolMessage

// ---------------------- PAIRING MESSAGES ----------------------

@Serializable
data class PairRequest(
    val controllerEphemeralPubKey: String, // Base64
    val controllerIdentityPubKey: String,  // Base64
    val controllerNonce: String,           // Base64
    val timestampMs: Long
) : ProtocolMessage

@Serializable
data class PairResponse(
    val agentEphemeralPubKey: String,      // Base64
    val agentIdentityPubKey: String,       // Base64
    val agentNonce: String,                // Base64
    val agentSignature: String,            // Base64 (Sig_Id_A)
    val timestampMs: Long
) : ProtocolMessage

@Serializable
data class PairConfirm(
    val controllerSignature: String        // Base64 (Sig_Id_C)
) : ProtocolMessage

@Serializable
data class PairComplete(
    val success: Boolean,
    val message: String
) : ProtocolMessage

// ---------------------- AUTH & SESSION MESSAGES ----------------------

@Serializable
data class AuthHandshake(
    val ephemeralPubKey: String,          // Base64
    val staticEncrypted: String = "",     // Base64
    val timestampMs: Long
) : ProtocolMessage

@Serializable
data class AuthHandshakeInit(
    val ephemeralPubKey: String,          // Base64 (32 bytes)
    val timestampMs: Long,
    val signature: String                 // Base64 (64 bytes Ed25519)
) : ProtocolMessage

@Serializable
data class AuthHandshakeResponse(
    val ephemeralPubKey: String,          // Base64 (32 bytes)
    val timestampMs: Long,
    val signature: String                 // Base64 (64 bytes Ed25519)
) : ProtocolMessage

@Serializable
data class RekeyRequest(
    val ephemeralPubKey: String,          // Base64
    val nonce: String,                    // Base64
    val timestampMs: Long
) : ProtocolMessage

@Serializable
data class RekeyResponse(
    val ephemeralPubKey: String,          // Base64
    val nonce: String,                    // Base64
    val timestampMs: Long
) : ProtocolMessage

@Serializable
data class TransportErrorMessage(
    val errorCode: Int,
    val description: String,
    val timestampMs: Long = 0L
) : ProtocolMessage

@Serializable
data class HeartbeatPing(
    val timestampMs: Long
) : ProtocolMessage

@Serializable
data class HeartbeatPong(
    val echoTimestampMs: Long
) : ProtocolMessage

// ---------------------- CONTROL COMMANDS ----------------------

@Serializable
data class ControlTap(
    val xRatio: Float, // Normalized 0.0 .. 1.0
    val yRatio: Float  // Normalized 0.0 .. 1.0
) : ProtocolMessage

@Serializable
data class ControlSwipe(
    val startXRatio: Float,
    val startYRatio: Float,
    val endXRatio: Float,
    val endYRatio: Float,
    val durationMs: Long
) : ProtocolMessage

@Serializable
data class ControlKey(
    val keyCode: Int // Android KeyEvent code
) : ProtocolMessage

@Serializable
data class ControlText(
    val text: String
) : ProtocolMessage

@Serializable
data class ControlGlobalAction(
    val action: Int // Back=1, Home=2, Recents=3, Notifications=4, LockScreen=8
) : ProtocolMessage {
    companion object {
        const val ACTION_BACK = 1
        const val ACTION_HOME = 2
        const val ACTION_RECENTS = 3
        const val ACTION_NOTIFICATIONS = 4
        const val ACTION_LOCK_SCREEN = 8
        val ALLOWED_ACTIONS = setOf(
            ACTION_BACK,
            ACTION_HOME,
            ACTION_RECENTS,
            ACTION_NOTIFICATIONS,
            ACTION_LOCK_SCREEN
        )
    }
}

@Serializable
data class ControlModeMessage(
    val enabled: Boolean
) : ProtocolMessage

// ---------------------- AUDIO STREAMING ----------------------

@Serializable
data class AudioControlMessage(
    val enabled: Boolean,
    val sampleRateHz: Int = 16000
) : ProtocolMessage

@Serializable
data class AudioFrameMessage(
    val timestampUs: Long,
    val pcmBytes: ByteArray
) : ProtocolMessage {
    fun encodeToBinary(): ByteArray {
        val out = ByteBuffer.allocate(HEADER_SIZE_BYTES + pcmBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
        out.putLong(timestampUs)
        out.put(pcmBytes)
        return out.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFrameMessage) return false
        return timestampUs == other.timestampUs && pcmBytes.contentEquals(other.pcmBytes)
    }

    override fun hashCode(): Int {
        var result = timestampUs.hashCode()
        result = 31 * result + pcmBytes.contentHashCode()
        return result
    }

    companion object {
        const val HEADER_SIZE_BYTES = 8

        fun decodeFromBinary(bytes: ByteArray): AudioFrameMessage {
            require(bytes.size >= HEADER_SIZE_BYTES) {
                "AudioFrameMessage binary payload too short: ${bytes.size}"
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val timestampUs = buf.long
            val pcm = ByteArray(bytes.size - HEADER_SIZE_BYTES)
            buf.get(pcm)
            return AudioFrameMessage(timestampUs = timestampUs, pcmBytes = pcm)
        }
    }
}

// ---------------------- SCREEN STREAMING ----------------------

@Serializable
data class ScreenConfig(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val orientation: Int
) : ProtocolMessage

@Serializable
data class ScreenStreamControl(
    val start: Boolean,
    val maxFps: Int = 10,
    val bitrateBps: Int = 320_000,
    val scale: Float = 0.32f
) : ProtocolMessage

@Serializable
data class RecordingStateMessage(
    val enabled: Boolean
) : ProtocolMessage

@Serializable
data class RevokeCastMessage(
    val reason: String = "User requested revoke"
) : ProtocolMessage

// ---------------------- EMERGENCY / KILL SWITCH ----------------------

@Serializable
data class KillRequest(
    val controllerSignature: String, // Base64 signature of "KILL" + nonce + time
    val sessionNonce: Long,
    val timestampMs: Long,
    val tier: Int // 1 = Soft/App Quarantine, 2 = Hard/Device Owner Reboot
) : ProtocolMessage

@Serializable
data class SessionClose(
    val reasonCode: Int,
    val description: String
) : ProtocolMessage
