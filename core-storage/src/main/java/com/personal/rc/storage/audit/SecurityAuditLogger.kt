package com.personal.rc.storage.audit

import android.util.Log

enum class SecuritySeverity {
    INFO,
    WARNING,
    CRITICAL
}

enum class SecurityEventType {
    UNKNOWN_DEVICE_DETECTED,
    PAIRING_INITIATED,
    PAIRING_SUCCESS,
    PAIRING_FAILURE,
    AUTHENTICATION_SUCCESS,
    AUTHENTICATION_FAILURE,
    SESSION_ESTABLISHED,
    SESSION_TERMINATED,
    REKEY_SUCCESS,
    REPLAY_ATTACK_DETECTED,
    INVALID_PACKET_CORRUPTED,
    KILL_SWITCH_TRIGGERED,
    SESSION_EXPIRED,
    RATE_LIMITED,
    ACCESSIBILITY_SERVICE_DISABLED
}

data class SecurityEvent(
    val eventType: SecurityEventType,
    val severity: SecuritySeverity,
    val description: String,
    val peerFingerprint: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

object SecurityAuditLogger {
    private const val TAG = "SecurityAudit"

    fun log(event: SecurityEvent) {
        val safeLog = "[${event.severity}] ${event.eventType}: ${event.description} " +
                (event.peerFingerprint?.let { "(Peer: $it)" } ?: "")

        when (event.severity) {
            SecuritySeverity.INFO -> Log.i(TAG, safeLog)
            SecuritySeverity.WARNING -> Log.w(TAG, safeLog)
            SecuritySeverity.CRITICAL -> Log.e(TAG, safeLog)
        }
    }
}
