package com.personal.rc.protocol.model

import kotlinx.serialization.Serializable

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
    val maxFps: Int = 15,
    val bitrateBps: Int = 600_000,
    val scale: Float = 0.4f
) : ProtocolMessage

@Serializable
data class RecordingStateMessage(
    val enabled: Boolean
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
