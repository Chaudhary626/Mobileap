package com.personal.rc.controller.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.personal.rc.controller.session.ControllerSessionCoordinator
import com.personal.rc.controller.session.ControllerState
import kotlinx.coroutines.launch

class ControllerActivity : ComponentActivity() {

    private lateinit var sessionCoordinator: ControllerSessionCoordinator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionCoordinator = ControllerSessionCoordinator(applicationContext)

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    ControllerScreen(sessionCoordinator = sessionCoordinator)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        sessionCoordinator.trustStore.syncFlows()
    }

    override fun onDestroy() {
        sessionCoordinator.stopDiscovery()
        sessionCoordinator.disconnectSession()
        super.onDestroy()
    }
}

@Composable
fun ControllerScreen(sessionCoordinator: ControllerSessionCoordinator) {
    val state by sessionCoordinator.controllerState.collectAsState()
    val agent by sessionCoordinator.discoveredAgent.collectAsState()
    val activeSasCode by sessionCoordinator.activeSasCode.collectAsState()
    val isPaired by sessionCoordinator.trustStore.isPairedFlow.collectAsState()
    val pinnedPeerName by sessionCoordinator.trustStore.pinnedPeerNameFlow.collectAsState()

    var showKillDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Remote Controller",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Phase 1 - Cryptographic Pairing & Session Engine",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.Gray
            )

            Spacer(modifier = Modifier.height(24.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = when (state) {
                        ControllerState.SESSION_CONNECTED -> Color(0xFFE8F5E9)
                        ControllerState.AGENT_FOUND -> Color(0xFFE3F2FD)
                        ControllerState.SEARCHING_AGENT -> Color(0xFFFFF9C4)
                        ControllerState.PAIRING_ACTIVE -> Color(0xFFFFF3E0)
                        ControllerState.DISCONNECTED -> Color(0xFFEEEEEE)
                    }
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Status: ${state.name}",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (agent != null) "Agent: ${agent?.serviceName} (${agent?.host?.hostAddress}:${agent?.port})" else "No Agent Discovered",
                        fontSize = 14.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isPaired) "Trust: Paired with Agent (${pinnedPeerName ?: "PairedAgent"})" else "Trust: Not Paired",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = { sessionCoordinator.startDiscovery() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Search LAN")
                }

                if (!isPaired && agent != null) {
                    Button(
                        onClick = { sessionCoordinator.startPairing {} },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Pair Device")
                    }
                }

                if (isPaired && state != ControllerState.SESSION_CONNECTED && agent != null) {
                    Button(
                        onClick = { sessionCoordinator.connectSession() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Connect")
                    }
                }
            }
        }

        // SAS Code Dialog
        if (activeSasCode != null) {
            AlertDialog(
                onDismissRequest = { sessionCoordinator.confirmSas(false) },
                title = { Text("Verify Pairing Code") },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Verify that the Agent screen shows this exact 6-digit code:")
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = activeSasCode ?: "",
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = { sessionCoordinator.confirmSas(true) }) {
                        Text("Confirm Match")
                    }
                },
                dismissButton = {
                    OutlinedButton(onClick = { sessionCoordinator.confirmSas(false) }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // Emergency Kill Switch Dialog
        if (showKillDialog) {
            AlertDialog(
                onDismissRequest = { showKillDialog = false },
                title = { Text("EMERGENCY KILL SWITCH") },
                text = {
                    Text("This will send a signed emergency command to the Agent to immediately terminate sessions, wipe all cryptographic keys, unpair devices, and quarantine the app.")
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showKillDialog = false
                            scope.launch {
                                sessionCoordinator.triggerKillSwitch(tier = 1)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("EXECUTE KILL")
                    }
                },
                dismissButton = {
                    OutlinedButton(onClick = { showKillDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            if (state == ControllerState.SESSION_CONNECTED) {
                Button(
                    onClick = { showKillDialog = true },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("EMERGENCY KILL SWITCH")
                }
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { sessionCoordinator.disconnectSession() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Disconnect Session")
                }
            }
        }
    }
}
