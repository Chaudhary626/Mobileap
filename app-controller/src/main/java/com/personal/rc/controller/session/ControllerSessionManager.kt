package com.personal.rc.controller.session

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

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
