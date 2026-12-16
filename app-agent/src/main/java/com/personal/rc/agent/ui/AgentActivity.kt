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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import com.personal.rc.agent.service.RelayConnectionState
import com.personal.rc.storage.TrustStore

class AgentActivity : ComponentActivity() {

    private lateinit var trustStore: TrustStore
    private var triggerScreenCaptureRequest: (() -> Unit)? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        trustStore = TrustStore(applicationContext)
        trustStore.getOrCreateRelayToken()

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
                            AgentForegroundService.revokeMediaProjection(this@AgentActivity)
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
    val relayState by AgentForegroundService.relayState.collectAsState()
    val relayErrorMessage by AgentForegroundService.relayErrorMessage.collectAsState()
    val vaultFailoverActive by AgentForegroundService.vaultFailoverActive.collectAsState()
    val savedRelayHost by trustStore.relayHostFlow.collectAsState()
    val savedRelayPort by trustStore.relayPortFlow.collectAsState()
    val savedRelayToken by trustStore.relayTokenFlow.collectAsState()
    val relayEnabled by trustStore.relayEnabledFlow.collectAsState()
    val guardModeEnabled by trustStore.guardModeEnabledFlow.collectAsState()

    var hostInput by remember { mutableStateOf(savedRelayHost) }
    var portInput by remember { mutableStateOf(savedRelayPort.toString()) }
    var tokenInput by remember { mutableStateOf(savedRelayToken) }

    LaunchedEffect(savedRelayHost) { hostInput = savedRelayHost }
    LaunchedEffect(savedRelayPort) { portInput = savedRelayPort.toString() }
    LaunchedEffect(savedRelayToken) { tokenInput = savedRelayToken }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AgentForegroundService.grantMediaProjection(context, result.resultCode, result.data!!)
        }
    }

    var isMicPermissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        isMicPermissionGranted = granted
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isScreenCaptureGranted) {
                                "Screen Capture: Permission Granted"
                            } else {
                                "Screen Capture: Permission Not Granted"
                            },
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                            modifier = Modifier.weight(1f)
                        )
                        if (isScreenCaptureGranted) {
                            Surface(
                                color = Color(0xFF2E7D32),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(
                                    text = "ACTIVE",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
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
                    if (isScreenCaptureGranted) {
                        OutlinedButton(
                            onClick = { AgentForegroundService.revokeMediaProjection(context) },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Kill / Revoke Cast")
                        }
                    } else {
                        Button(
                            onClick = requestScreenCapture,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Grant / Regenerate Cast")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (isMicPermissionGranted) Color(0xFFE8F5E9) else Color(0xFFFFF3E0)
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (isMicPermissionGranted) {
                            "Microphone Audio: Permission Granted"
                        } else {
                            "Microphone Audio: Permission Not Granted"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isMicPermissionGranted) {
                            "RECORD_AUDIO granted. Controller can listen to live microphone audio when requested."
                        } else {
                            "Grant microphone access so Controller can listen to live audio or record with sound."
                        },
                        fontSize = 13.sp
                    )
                    if (!isMicPermissionGranted) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Grant Microphone Permission")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = when (relayState) {
                        RelayConnectionState.BRIDGED -> Color(0xFFE8F5E9)
                        RelayConnectionState.WAITING_FOR_CONTROLLER -> Color(0xFFE3F2FD)
                        RelayConnectionState.CONNECTING -> Color(0xFFFFF9C4)
                        RelayConnectionState.ERROR -> Color(0xFFFFEBEE)
                        RelayConnectionState.DISABLED -> Color(0xFFF5F5F5)
                    }
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Relay Server (Internet Mode)",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 16.sp
                            )
                            Text(
                                text = "Status: ${relayState.name}",
                                fontSize = 13.sp,
                                color = Color.DarkGray
                            )
                        }
                        Switch(
                            checked = relayEnabled,
                            onCheckedChange = { checked ->
                                trustStore.saveRelayConfig(
                                    host = hostInput,
                                    port = portInput.toIntOrNull() ?: TrustStore.DEFAULT_RELAY_PORT,
                                    token = tokenInput,
                                    enabled = checked
                                )
                            }
                        )
                    }

                    if (relayErrorMessage != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = relayErrorMessage ?: "",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = hostInput,
                            onValueChange = { hostInput = it },
                            label = { Text("Relay Host") },
                            placeholder = { Text("api.streamhive.fun") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = { portInput = it },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.width(96.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = { Text("Room Token (32-hex)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { trustStore.generateNewRelayToken() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Regenerate")
                        }
                        Button(
                            onClick = {
                                trustStore.saveRelayConfig(
                                    host = hostInput,
                                    port = portInput.toIntOrNull() ?: TrustStore.DEFAULT_RELAY_PORT,
                                    token = tokenInput
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save")
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "Guard Mode (Offline Triggers)",
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp
                            )
                            Text(
                                text = "Auto-stream unlock, USB OTG, or app opens directly to encrypted VPS Vault when offline",
                                fontSize = 11.sp,
                                color = Color.Gray
                            )
                        }
                        Switch(
                            checked = guardModeEnabled,
                            onCheckedChange = { checked ->
                                trustStore.setGuardModeEnabled(checked)
                            }
                        )
                    }

                    if (vaultFailoverActive) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEBEE))
                        ) {
                            Text(
                                text = "VPS Vault Failover Active (RAM-only encrypted stream)",
                                color = Color(0xFFB71C1C),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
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
