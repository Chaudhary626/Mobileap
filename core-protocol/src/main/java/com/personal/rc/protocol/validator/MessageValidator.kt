package com.personal.rc.protocol.validator

import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.AudioControlMessage
import com.personal.rc.protocol.model.AuthHandshakeInit
import com.personal.rc.protocol.model.AuthHandshakeResponse
import com.personal.rc.protocol.model.ControlGlobalAction
import com.personal.rc.protocol.model.ControlKey
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.HeartbeatPing
import com.personal.rc.protocol.model.HeartbeatPong
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.protocol.model.RekeyRequest
import com.personal.rc.protocol.model.RekeyResponse
import com.personal.rc.protocol.model.ScreenConfig
import com.personal.rc.protocol.model.ScreenStreamControl
import com.personal.rc.protocol.model.TransportErrorMessage

/**
 * Strict sanity, boundary, and authorization validator for protocol messages.
 */
object MessageValidator {

    private const val MAX_CLOCK_SKEW_MS = 60_000L // 60 seconds
    private const val MAX_TEXT_LENGTH = 1_000

    /**
     * Enforces message category and type authorization policy.
     * Allows Phase 1 & 2 transport/session categories plus MVP control and screen categories.
     * Rejects unimplemented media/file categories and unknown types.
     */
    fun authorizeCategoryAndType(category: Byte, type: Byte) {
        when (category) {
            FrameConstants.CATEGORY_PAIRING,
            FrameConstants.CATEGORY_AUTH,
            FrameConstants.CATEGORY_HEARTBEAT,
            FrameConstants.CATEGORY_SYSTEM,
            FrameConstants.CATEGORY_KILL,
            FrameConstants.CATEGORY_CLOSE -> {
                // Allowed Phase 1 & 2 transport/session categories
            }
            FrameConstants.CATEGORY_CONTROL -> {
                when (type) {
                    FrameConstants.TYPE_CONTROL_TAP,
                    FrameConstants.TYPE_CONTROL_SWIPE,
                    FrameConstants.TYPE_CONTROL_KEY,
                    FrameConstants.TYPE_CONTROL_TEXT,
                    FrameConstants.TYPE_CONTROL_GLOBAL_ACTION,
                    FrameConstants.TYPE_CONTROL_MODE -> {
                        // Allowed control input & control lock types
                    }
                    else -> {
                        throw SecurityException("Unauthorized control message type: $type")
                    }
                }
            }
            FrameConstants.CATEGORY_SCREEN -> {
                when (type) {
                    FrameConstants.TYPE_SCREEN_CONFIG,
                    FrameConstants.TYPE_SCREEN_FRAME,
                    FrameConstants.TYPE_SCREEN_CONTROL,
                    FrameConstants.TYPE_RECORDING_STATE,
                    FrameConstants.TYPE_REVOKE_CAST -> {
                        // Allowed screen streaming & recording state types
                    }
                    else -> {
                        throw SecurityException("Unauthorized screen message type: $type")
                    }
                }
            }
            FrameConstants.CATEGORY_AUDIO -> {
                when (type) {
                    FrameConstants.TYPE_AUDIO_CONTROL,
                    FrameConstants.TYPE_AUDIO_FRAME -> {
                        // Allowed live audio control & PCM frame types
                    }
                    else -> {
                        throw SecurityException("Unauthorized audio message type: $type")
                    }
                }
            }
            FrameConstants.CATEGORY_MEDIA,
            FrameConstants.CATEGORY_FILE -> {
                throw SecurityException("Unauthorized Phase 3+ message category rejected by transport: $category")
            }
            else -> {
                throw SecurityException("Unknown/unsupported protocol message category: $category")
            }
        }
    }

    fun validateAuthHandshakeInit(init: AuthHandshakeInit) {
        val skew = Math.abs(System.currentTimeMillis() - init.timestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "AuthHandshakeInit clock skew too high: ${skew}ms" }
        require(init.ephemeralPubKey.isNotBlank()) { "Missing ephemeral public key" }
        require(init.signature.isNotBlank()) { "Missing auth signature" }
    }

    fun validateAuthHandshakeResponse(resp: AuthHandshakeResponse) {
        val skew = Math.abs(System.currentTimeMillis() - resp.timestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "AuthHandshakeResponse clock skew too high: ${skew}ms" }
        require(resp.ephemeralPubKey.isNotBlank()) { "Missing ephemeral public key" }
        require(resp.signature.isNotBlank()) { "Missing auth signature" }
    }

    fun validateRekeyRequest(req: RekeyRequest) {
        val skew = Math.abs(System.currentTimeMillis() - req.timestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "RekeyRequest clock skew too high: ${skew}ms" }
        require(req.ephemeralPubKey.isNotBlank()) { "Missing rekey ephemeral public key" }
        require(req.nonce.isNotBlank()) { "Missing rekey nonce" }
    }

    fun validateRekeyResponse(resp: RekeyResponse) {
        val skew = Math.abs(System.currentTimeMillis() - resp.timestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "RekeyResponse clock skew too high: ${skew}ms" }
        require(resp.ephemeralPubKey.isNotBlank()) { "Missing rekey ephemeral public key" }
        require(resp.nonce.isNotBlank()) { "Missing rekey nonce" }
    }

    fun validateHeartbeatPing(ping: HeartbeatPing) {
        val skew = Math.abs(System.currentTimeMillis() - ping.timestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "HeartbeatPing clock skew too high: ${skew}ms" }
    }

    fun validateHeartbeatPong(pong: HeartbeatPong) {
        val skew = Math.abs(System.currentTimeMillis() - pong.echoTimestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "HeartbeatPong echo timestamp skew too high: ${skew}ms" }
    }

    fun validateTransportError(err: TransportErrorMessage) {
        require(err.errorCode in 1..100) { "Invalid transport error code: ${err.errorCode}" }
    }

    fun validateTap(tap: ControlTap) {
        require(tap.xRatio in 0.0f..1.0f) { "Tap xRatio out of bounds: ${tap.xRatio}" }
        require(tap.yRatio in 0.0f..1.0f) { "Tap yRatio out of bounds: ${tap.yRatio}" }
    }

    fun validateSwipe(swipe: ControlSwipe) {
        require(swipe.startXRatio in 0.0f..1.0f) { "Swipe startXRatio out of bounds: ${swipe.startXRatio}" }
        require(swipe.startYRatio in 0.0f..1.0f) { "Swipe startYRatio out of bounds: ${swipe.startYRatio}" }
        require(swipe.endXRatio in 0.0f..1.0f) { "Swipe endXRatio out of bounds: ${swipe.endXRatio}" }
        require(swipe.endYRatio in 0.0f..1.0f) { "Swipe endYRatio out of bounds: ${swipe.endYRatio}" }
        require(swipe.durationMs in 10L..5_000L) { "Swipe durationMs out of range: ${swipe.durationMs}" }
    }

    fun validateText(text: ControlText) {
        require(text.text.length <= MAX_TEXT_LENGTH) { "ControlText exceeds maximum allowed length: ${text.text.length}" }
    }

    fun validateKey(key: ControlKey) {
        require(key.keyCode in 0..350) { "ControlKey keyCode out of bounds: ${key.keyCode}" }
    }

    fun validateGlobalAction(globalAction: ControlGlobalAction) {
        require(globalAction.action in ControlGlobalAction.ALLOWED_ACTIONS) {
            "Unsupported ControlGlobalAction: ${globalAction.action}"
        }
    }

    fun validateScreenConfig(config: ScreenConfig) {
        require(config.width in 240..3840) { "Screen width out of bounds: ${config.width}" }
        require(config.height in 240..3840) { "Screen height out of bounds: ${config.height}" }
        require(config.dpi in 100..800) { "Screen DPI out of bounds: ${config.dpi}" }
    }

    fun validateScreenStreamControl(ctrl: ScreenStreamControl) {
        require(ctrl.maxFps in 1..60) { "ScreenStreamControl maxFps out of bounds: ${ctrl.maxFps}" }
        require(ctrl.bitrateBps in 100_000..20_000_000) {
            "ScreenStreamControl bitrateBps out of bounds: ${ctrl.bitrateBps}"
        }
        require(ctrl.scale in 0.1f..1.0f) { "ScreenStreamControl scale out of bounds: ${ctrl.scale}" }
    }

    fun validateAudioControl(ctrl: AudioControlMessage) {
        require(ctrl.sampleRateHz in 8_000..48_000) {
            "AudioControlMessage sampleRateHz out of bounds: ${ctrl.sampleRateHz}"
        }
    }

    fun validateKillRequest(kill: KillRequest) {
        val skew = Math.abs(System.currentTimeMillis() - kill.timestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "KillRequest timestamp clock skew too high: ${skew}ms" }
        require(kill.tier in 1..2) { "Invalid KillRequest tier: ${kill.tier}" }
        require(kill.controllerSignature.isNotBlank()) { "KillRequest missing cryptographic signature" }
    }
}
