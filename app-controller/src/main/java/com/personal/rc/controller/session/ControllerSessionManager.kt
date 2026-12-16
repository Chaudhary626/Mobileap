package com.personal.rc.controller.session

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

/**
 * Application-scoped singleton owning the active ControllerSessionCoordinator so sessions
 * and active MP4 recordings outlive Activity/ViewModel teardown (back button / task swipe).
 */
class ControllerSessionManager private constructor(context: Context) {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val coordinator = ControllerSessionCoordinator(
        context = context.applicationContext,
        scope = appScope
    )

    val isControlEnabledFlow: StateFlow<Boolean> get() = coordinator.isControlEnabledFlow
    val isAudioListeningFlow: StateFlow<Boolean> get() = coordinator.isAudioListeningFlow
    val isAudioRecordingFlow: StateFlow<Boolean> get() = coordinator.isAudioRecordingFlow
    val audioRecordingDurationSecFlow: StateFlow<Long> get() = coordinator.audioRecordingDurationSecFlow
    val audioStatusMessageFlow: StateFlow<String?> get() = coordinator.audioStatusMessageFlow

    fun setControlEnabled(enabled: Boolean) = coordinator.setControlEnabled(enabled)
    fun setAudioListening(enabled: Boolean) = coordinator.setAudioListening(enabled)
    fun startAudioRecording() = coordinator.startAudioRecording()
    fun stopAudioRecording() = coordinator.stopAudioRecording()
    fun reconnectSavedPhone(): Boolean = coordinator.reconnectSavedPhone()
    fun revokeRemoteCast(reason: String = "Revoked from Controller") = coordinator.revokeRemoteCast(reason)

    companion object {
        @Volatile
        private var instance: ControllerSessionManager? = null

        fun getInstance(context: Context): ControllerSessionManager {
            return instance ?: synchronized(this) {
                instance ?: ControllerSessionManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
