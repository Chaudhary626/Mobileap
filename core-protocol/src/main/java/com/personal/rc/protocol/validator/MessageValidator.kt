package com.personal.rc.protocol.validator

import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.protocol.model.ScreenConfig

/**
 * Strict sanity and boundary validator for all incoming protocol messages.
 */
object MessageValidator {

    private const val MAX_CLOCK_SKEW_MS = 60_000L // 60 seconds
    private const val MAX_TEXT_LENGTH = 1_000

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

    fun validateScreenConfig(config: ScreenConfig) {
        require(config.width in 240..3840) { "Screen width out of bounds: ${config.width}" }
        require(config.height in 240..3840) { "Screen height out of bounds: ${config.height}" }
        require(config.dpi in 100..800) { "Screen DPI out of bounds: ${config.dpi}" }
    }

    fun validateKillRequest(kill: KillRequest) {
        val skew = Math.abs(System.currentTimeMillis() - kill.timestampMs)
        require(skew <= MAX_CLOCK_SKEW_MS) { "KillRequest timestamp clock skew too high: ${skew}ms" }
        require(kill.tier in 1..2) { "Invalid KillRequest tier: ${kill.tier}" }
        require(kill.controllerSignature.isNotBlank()) { "KillRequest missing cryptographic signature" }
    }
}
