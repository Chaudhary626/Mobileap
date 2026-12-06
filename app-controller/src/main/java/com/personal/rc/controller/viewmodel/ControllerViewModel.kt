package com.personal.rc.controller.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.personal.rc.controller.session.ControllerSessionCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * ViewModel retaining ControllerSessionCoordinator across configuration changes such as rotation.
 */
class ControllerViewModel(application: Application) : AndroidViewModel(application) {

    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val sessionCoordinator = ControllerSessionCoordinator(
        context = application.applicationContext,
        scope = coordinatorScope
    )

    override fun onCleared() {
        sessionCoordinator.stopDiscovery()
        sessionCoordinator.disconnectSession()
        coordinatorScope.cancel()
        super.onCleared()
    }
}
