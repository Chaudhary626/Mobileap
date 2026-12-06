package com.personal.rc.agent.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.personal.rc.agent.input.RemoteAccessibilityService
import com.personal.rc.agent.service.AgentForegroundService
import com.personal.rc.agent.service.AgentServiceState
import com.personal.rc.storage.TrustStore

class AgentActivity : ComponentActivity() {

    private lateinit var trustStore: TrustStore
    private var triggerScreenCaptureRequest: (() -> Unit)? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        trustStore = TrustStore(applicationContext)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // Start background service
        val serviceIntent = Intent(this, AgentForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AgentScreen(
                        trustStore = trustStore,
                        onUnpair = {
                            trustStore.unpair()
                        },
                        onOpenAccessibilitySettings = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onRegisterScreenCaptureTrigger = { trigger ->
                            triggerScreenCaptureRequest = trigger
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        trustStore.syncFlows()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (AgentForegroundService.activeSasCode.value != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    AgentForegroundService.confirmSas(true)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    AgentForegroundService.confirmSas(false)
                    return true
                }
            }
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_UP &&
            !AgentForegroundService.isScreenCaptureGranted.value
        ) {
            triggerScreenCaptureRequest?.invoke()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

@Composable
fun AgentScreen(
    trustStore: TrustStore,
    onUnpair: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRegisterScreenCaptureTrigger: ((() -> Unit)?) -> Unit
) {
    val context = LocalContext.current
    val serviceState by AgentForegroundService.serviceState.collectAsState()
    val activeSasCode by AgentForegroundService.activeSasCode.collectAsState()
    val isPaired by trustStore.isPairedFlow.collectAsState()
    val pinnedPeerName by trustStore.pinnedPeerNameFlow.collectAsState()
    val isAccessibilityEnabled by RemoteAccessibilityService.isServiceEnabledFlow.collectAsState()
    val isScreenCaptureGranted by AgentForegroundService.isScreenCaptureGranted.collectAsState()

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AgentForegroundService.setMediaProjectionPermission(result.resultCode, result.data!!)
        }
    }

    val requestScreenCapture: () -> Unit = remember(context, mediaProjectionLauncher) {
        {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(manager.createScreenCaptureIntent())
        }
    }

    DisposableEffect(requestScreenCapture) {
        onRegisterScreenCaptureTrigger(requestScreenCapture)
        onDispose { onRegisterScreenCaptureTrigger(null) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                text = "Remote Control Agent",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Remote Control Agent - Secure Transport, Input & Screen",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.Gray,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = when (serviceState) {
                        AgentServiceState.SESSION_ACTIVE -> Color(0xFFE8F5E9)
                        AgentServiceState.READY_PAIRED -> Color(0xFFE3F2FD)
                        AgentServiceState.PAIRING_MODE -> Color(0xFFFFF3E0)
                        AgentServiceState.STOPPED -> Color(0xFFFFEBEE)
                    }
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = when (serviceState) {
                            AgentServiceState.SESSION_ACTIVE -> "Status: SESSION_CONNECTED"
                            AgentServiceState.READY_PAIRED -> "Status: PAIRED / READY"
                            AgentServiceState.PAIRING_MODE -> "Status: PAIRING_MODE"
                            AgentServiceState.STOPPED -> "Status: STOPPED"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = when {
                            serviceState == AgentServiceState.SESSION_ACTIVE ->
                                "Device: Controller trusted (${pinnedPeerName ?: "PairedController"}) - Session Connected"
                            isPaired ->
                                "Device: Controller trusted (${pinnedPeerName ?: "PairedController"}) - Awaiting Connection"
                            else ->
                                "Device: Not Paired (Awaiting Controller)"
                        },
                        fontSize = 14.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (isAccessibilityEnabled) Color(0xFFE8F5E9) else Color(0xFFFFF3E0)
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (isAccessibilityEnabled) {
                            "Remote Input (Accessibility): Enabled"
                        } else {
                            "Remote Input (Accessibility): Disabled"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isAccessibilityEnabled) {
                            "Accessibility service active. Ready to inject remote gestures and keys."
                        } else {
                            "Enable 'RC Agent Remote Input' in Accessibility Settings to allow touch and key control."
                        },
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onOpenAccessibilitySettings,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (isAccessibilityEnabled) {
                                "Open Accessibility Settings"
                            } else {
                                "Enable Accessibility Service"
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (isScreenCaptureGranted) Color(0xFFE8F5E9) else Color(0xFFFFF3E0)
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (isScreenCaptureGranted) {
                            "Screen Capture: Permission Granted"
                        } else {
                            "Screen Capture: Permission Not Granted"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isScreenCaptureGranted) {
                            "MediaProjection authorized. Controller can start live screen streaming."
                        } else {
                            "Grant screen capture consent (or press Volume Up) so Controller can view this screen."
                        },
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = requestScreenCapture,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (isScreenCaptureGranted) {
                                "Re-grant Screen Capture Permission"
                            } else {
                                "Grant Screen Capture Permission"
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }

        if (activeSasCode != null) {
            AlertDialog(
                onDismissRequest = { AgentForegroundService.confirmSas(false) },
                title = { Text("Verify Pairing Code") },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Compare this 6-digit code with the Controller screen:")
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = activeSasCode ?: "",
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Broken screen? Press Volume Up to confirm or Volume Down to reject.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.Gray,
                            textAlign = TextAlign.Center
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        AgentForegroundService.confirmSas(true)
                    }) {
                        Text("Confirm Match")
                    }
                },
                dismissButton = {
                    OutlinedButton(onClick = { AgentForegroundService.confirmSas(false) }) {
                        Text("Reject")
                    }
                }
            )
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            if (isPaired) {
                Button(
                    onClick = {
                        onUnpair()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Unpair Device")
                }
            }
        }
    }
}
