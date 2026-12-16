package com.personal.rc.controller.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.personal.rc.controller.session.ControllerSessionCoordinator
import com.personal.rc.controller.session.ControllerSessionManager
import com.personal.rc.controller.ui.ControllerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground service keeping continuous remote MP4 recording and VPS Vault auto-sync alive
 * when the Controller UI is backgrounded or swiped from recents.
 */
class ControllerForegroundService : Service() {

    companion object {
        private const val TAG = "ControllerFgService"
        private const val CHANNEL_ID = "rc_controller_recording"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_START = "com.personal.rc.controller.action.START_FOREGROUND"
        const val ACTION_STOP_RECORDING = "com.personal.rc.controller.action.STOP_RECORDING"

        fun ensureRunning(context: Context) {
            val intent = Intent(context, ControllerForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun formatDuration(seconds: Long): String {
            val mins = seconds / 60L
            val secs = seconds % 60L
            return "%02d:%02d".format(mins, secs)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var coordinator: ControllerSessionCoordinator
    private var notificationObserverJob: Job? = null
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        coordinator = ControllerSessionManager.getInstance(this).coordinator
        createNotificationChannel()
        startForegroundInternal("Preparing background monitor...")
        observeCoordinatorState()
        registerConnectivityMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_RECORDING -> {
                Log.i(TAG, "Stop Recording triggered from notification action.")
                coordinator.stopRecording()
                coordinator.stopAudioRecording()
            }
            ACTION_START, null -> {
                startForegroundInternal(buildStatusText(
                    isRecording = coordinator.isRecordingFlow.value,
                    durationSec = coordinator.recordingDurationSecFlow.value,
                    isAudioRecording = coordinator.isAudioRecordingFlow.value,
                    audioDurationSec = coordinator.audioRecordingDurationSecFlow.value,
                    syncStatus = coordinator.vaultSyncStatusFlow.value
                ))
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterConnectivityMonitor()
        notificationObserverJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private data class FgStatusSnapshot(
        val isRecording: Boolean,
        val durationSec: Long,
        val isAudioRecording: Boolean,
        val audioDurationSec: Long,
        val syncStatus: String?
    )

    private fun observeCoordinatorState() {
        notificationObserverJob?.cancel()
        notificationObserverJob = serviceScope.launch {
            combine(
                coordinator.isRecordingFlow,
                coordinator.recordingDurationSecFlow,
                coordinator.isAudioRecordingFlow,
                coordinator.audioRecordingDurationSecFlow,
                coordinator.vaultSyncStatusFlow
            ) { isRecording, durationSec, isAudioRecording, audioDurationSec, syncStatus ->
                FgStatusSnapshot(isRecording, durationSec, isAudioRecording, audioDurationSec, syncStatus)
            }.collect { snap ->
                if (!snap.isRecording && !snap.isAudioRecording && snap.syncStatus == null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    updateNotification(
                        buildStatusText(
                            isRecording = snap.isRecording,
                            durationSec = snap.durationSec,
                            isAudioRecording = snap.isAudioRecording,
                            audioDurationSec = snap.audioDurationSec,
                            syncStatus = snap.syncStatus
                        )
                    )
                }
            }
        }
    }

    private fun buildStatusText(
        isRecording: Boolean,
        durationSec: Long,
        isAudioRecording: Boolean,
        audioDurationSec: Long,
        syncStatus: String?
    ): String {
        return when {
            isRecording && isAudioRecording ->
                "Recording MP4 (${formatDuration(durationSec)}) & M4A (${formatDuration(audioDurationSec)})"
            isRecording && syncStatus != null ->
                "Recording (${formatDuration(durationSec)}) • $syncStatus"
            isRecording ->
                "Recording remote screen • ${formatDuration(durationSec)}"
            isAudioRecording ->
                "Recording audio (.m4a) • ${formatDuration(audioDurationSec)}"
            syncStatus != null ->
                syncStatus
            else ->
                "Background session active"
        }
    }

    private fun registerConnectivityMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "Network available ($network): notifying coordinator.")
                coordinator.onNetworkRestored()
            }

            override fun onLost(network: Network) {
                val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                val stillConnected = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                if (!stillConnected) {
                    Log.w(TAG, "Active internet connectivity lost: finalizing active MP4 segment.")
                    coordinator.onNetworkLost()
                }
            }
        }
        connectivityCallback = callback
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering NetworkCallback: ${e.message}")
        }
    }

    private fun unregisterConnectivityMonitor() {
        val callback = connectivityCallback ?: return
        connectivityCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Remote Recording & Vault Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active remote screen MP4 recording and automatic VPS Vault synchronization."
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundInternal(contentText: String) {
        val notification = buildNotification(contentText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, ControllerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ControllerForegroundService::class.java).apply {
            action = ACTION_STOP_RECORDING
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PrivateRemoteControl")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)

        if (coordinator.isRecordingFlow.value) {
            builder.addAction(
                android.R.drawable.ic_media_pause,
                "Stop Recording",
                stopPending
            )
        }

        return builder.build()
    }
}
