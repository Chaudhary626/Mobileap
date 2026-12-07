package com.personal.rc.controller.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.personal.rc.controller.session.ControllerSessionCoordinator
import com.personal.rc.controller.session.ControllerSessionManager

/**
 * ViewModel exposing the singleton ControllerSessionCoordinator.
 * Intentionally does NOT disconnect on onCleared() so background recording & Vault sync keep running.
 */
class ControllerViewModel(application: Application) : AndroidViewModel(application) {

    val sessionCoordinator: ControllerSessionCoordinator =
        ControllerSessionManager.getInstance(application).coordinator
}
