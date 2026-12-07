package com.personal.rc.agent.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.personal.rc.protocol.model.ControlGlobalAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AccessibilityService enabling authenticated remote touch, swipe, key, text, and global navigation
 * input injection on the Agent device.
 */
class RemoteAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RemoteAccessibility"

        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        private val _isServiceEnabledFlow = MutableStateFlow(false)
        val isServiceEnabledFlow: StateFlow<Boolean> = _isServiceEnabledFlow.asStateFlow()

        @Volatile
        var onAppWindowOpened: ((String) -> Unit)? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isServiceEnabledFlow.value = true
        Log.i(TAG, "RemoteAccessibilityService connected and ready for remote input.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrBlank()) {
                onAppWindowOpened?.invoke(pkg)
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "RemoteAccessibilityService interrupted.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        _isServiceEnabledFlow.value = false
        Log.i(TAG, "RemoteAccessibilityService unbound.")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isServiceEnabledFlow.value = false
        Log.i(TAG, "RemoteAccessibilityService destroyed.")
        super.onDestroy()
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        var width = 0
        var height = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            width = bounds.width()
            height = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            width = metrics.widthPixels
            height = metrics.heightPixels
        }

        if (width <= 0 || height <= 0) {
            val fallback = resources.displayMetrics
            width = fallback.widthPixels.coerceAtLeast(1)
            height = fallback.heightPixels.coerceAtLeast(1)
        }
        return Pair(width, height)
    }

    private fun toScreenCoordinates(xRatio: Float, yRatio: Float): Pair<Float, Float> {
        val (width, height) = getScreenDimensions()
        val clampedX = xRatio.coerceIn(0.0f, 1.0f)
        val clampedY = yRatio.coerceIn(0.0f, 1.0f)
        val px = clampedX * (width - 1).coerceAtLeast(1).toFloat()
        val py = clampedY * (height - 1).coerceAtLeast(1).toFloat()
        return Pair(px, py)
    }

    /**
     * Injects a single tap at normalized [xRatio, yRatio] coordinates in [0.0f..1.0f].
     */
    fun injectTap(xRatio: Float, yRatio: Float, durationMs: Long = 50L): Boolean {
        val (px, py) = toScreenCoordinates(xRatio, yRatio)
        val clampedDuration = durationMs.coerceIn(1L, 1_000L)
        val path = Path().apply {
            moveTo(px, py)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDuration)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Tap completed at ($px, $py)")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Tap cancelled at ($px, $py)")
            }
        }, null)

        if (!dispatched) {
            Log.w(TAG, "dispatchGesture rejected tap at ($px, $py)")
        }
        return dispatched
    }

    /**
     * Injects a linear swipe from normalized [startXRatio, startYRatio] to [endXRatio, endYRatio].
     */
    fun injectSwipe(
        startXRatio: Float,
        startYRatio: Float,
        endXRatio: Float,
        endYRatio: Float,
        durationMs: Long = 250L
    ): Boolean {
        val (startPx, startPy) = toScreenCoordinates(startXRatio, startYRatio)
        val (endPx, endPy) = toScreenCoordinates(endXRatio, endYRatio)
        val clampedDuration = durationMs.coerceIn(10L, 5_000L)

        val path = Path().apply {
            moveTo(startPx, startPy)
            lineTo(endPx, endPy)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDuration)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Swipe completed from ($startPx, $startPy) to ($endPx, $endPy)")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Swipe cancelled from ($startPx, $startPy) to ($endPx, $endPy)")
            }
        }, null)

        if (!dispatched) {
            Log.w(TAG, "dispatchGesture rejected swipe from ($startPx, $startPy) to ($endPx, $endPy)")
        }
        return dispatched
    }

    /**
     * Maps ControlGlobalAction constants to Android Accessibility global actions.
     */
    fun injectGlobalAction(action: Int): Boolean {
        val androidAction = when (action) {
            ControlGlobalAction.ACTION_BACK -> GLOBAL_ACTION_BACK
            ControlGlobalAction.ACTION_HOME -> GLOBAL_ACTION_HOME
            ControlGlobalAction.ACTION_RECENTS -> GLOBAL_ACTION_RECENTS
            ControlGlobalAction.ACTION_NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
            ControlGlobalAction.ACTION_LOCK_SCREEN -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    GLOBAL_ACTION_LOCK_SCREEN
                } else {
                    Log.w(TAG, "GLOBAL_ACTION_LOCK_SCREEN requires API 28+")
                    return false
                }
            }
            else -> {
                Log.w(TAG, "Unsupported global action: $action")
                return false
            }
        }
        return performGlobalAction(androidAction)
    }

    /**
     * Injects text into the currently focused editable AccessibilityNodeInfo.
     */
    fun injectText(text: String): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: run {
            Log.w(TAG, "No focused input node found for text injection.")
            return false
        }
        return try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
    }

    /**
     * Handles common Android KeyEvents via Accessibility global actions, AudioManager, or focused node edits.
     */
    fun injectKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            KeyEvent.KEYCODE_HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            KeyEvent.KEYCODE_APP_SWITCH -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            KeyEvent.KEYCODE_VOLUME_UP -> {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audioManager.adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audioManager.adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                true
            }
            KeyEvent.KEYCODE_POWER -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else {
                    performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                }
            }
            KeyEvent.KEYCODE_DEL -> {
                val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: run {
                    Log.w(TAG, "No focused input node found for KEYCODE_DEL.")
                    return false
                }
                try {
                    val currentText = node.text?.toString() ?: ""
                    if (currentText.isEmpty()) {
                        return true
                    }
                    val updated = currentText.dropLast(1)
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } finally {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        node.recycle()
                    }
                }
            }
            else -> {
                Log.w(TAG, "Unsupported keyCode for remote injection: $keyCode")
                false
            }
        }
    }
}
