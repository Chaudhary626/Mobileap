package com.personal.rc.controller.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.personal.rc.controller.viewmodel.ControllerViewModel
import com.personal.rc.storage.TrustStore

class ControllerActivity : ComponentActivity() {

    private val viewModel: ControllerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val state by viewModel.sessionCoordinator.controllerState.collectAsState()
                    if (state == ControllerState.SESSION_CONNECTED) {
                        RemoteControlScreen(sessionCoordinator = viewModel.sessionCoordinator)
                    } else {
                        ControllerDashboardScreen(sessionCoordinator = viewModel.sessionCoordinator)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.sessionCoordinator.trustStore.syncFlows()
    }
}

@Composable
fun ControllerDashboardScreen(sessionCoordinator: ControllerSessionCoordinator) {
    val state by sessionCoordinator.controllerState.collectAsState()
    val agent by sessionCoordinator.discoveredAgent.collectAsState()
    val activeSasCode by sessionCoordinator.activeSasCode.collectAsState()
    val isPaired by sessionCoordinator.trustStore.isPairedFlow.collectAsState()
    val pinnedPeerName by sessionCoordinator.trustStore.pinnedPeerNameFlow.collectAsState()
    val connectionError by sessionCoordinator.connectionError.collectAsState()
    val savedRelayHost by sessionCoordinator.trustStore.relayHostFlow.collectAsState()
    val savedRelayPort by sessionCoordinator.trustStore.relayPortFlow.collectAsState()
    val savedRelayToken by sessionCoordinator.trustStore.relayTokenFlow.collectAsState()

    var manualIp by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf("52443") }
    var relayHostInput by remember { mutableStateOf(savedRelayHost) }
    var relayPortInput by remember { mutableStateOf(savedRelayPort.toString()) }
    var relayTokenInput by remember { mutableStateOf(savedRelayToken) }

    LaunchedEffect(savedRelayHost) { relayHostInput = savedRelayHost }
    LaunchedEffect(savedRelayPort) { relayPortInput = savedRelayPort.toString() }
    LaunchedEffect(savedRelayToken) { relayTokenInput = savedRelayToken }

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
                text = "Remote Controller",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Remote Controller - Secure Transport & Live Control",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.Gray,
                textAlign = TextAlign.Center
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
                    if (connectionError != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = connectionError ?: "",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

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

            Spacer(modifier = Modifier.height(20.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFF5F5F5))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Manual IP Connect",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Use when mDNS/NSD discovery is blocked on a hotspot or isolated Wi-Fi.",
                        fontSize = 12.sp,
                        color = Color.Gray
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = manualIp,
                            onValueChange = { manualIp = it },
                            label = { Text("Agent IPv4") },
                            placeholder = { Text("192.168.43.1") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = manualPort,
                            onValueChange = { manualPort = it },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.width(96.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                            sessionCoordinator.connectDirect(
                                host = manualIp,
                                port = manualPort.toIntOrNull() ?: 52443
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Connect / Target IP")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFEDE7F6))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Connect via Relay (Internet Mode)",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Connect over cellular or separate networks using your Relay Host and Room Token.",
                        fontSize = 12.sp,
                        color = Color.Gray
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = relayHostInput,
                            onValueChange = { relayHostInput = it },
                            label = { Text("Relay Host") },
                            placeholder = { Text("api.streamhive.fun") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = relayPortInput,
                            onValueChange = { relayPortInput = it },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.width(96.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = relayTokenInput,
                        onValueChange = { relayTokenInput = it },
                        label = { Text("Room Token (32-hex)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                            val port = relayPortInput.toIntOrNull() ?: TrustStore.DEFAULT_RELAY_PORT
                            if (isPaired) {
                                sessionCoordinator.connectViaRelay(
                                    host = relayHostInput,
                                    port = port,
                                    token = relayTokenInput
                                )
                            } else {
                                sessionCoordinator.startRelayPairing(
                                    host = relayHostInput,
                                    port = port,
                                    token = relayTokenInput
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isPaired) "Connect via Relay" else "Pair via Relay")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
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

        Column(modifier = Modifier.fillMaxWidth()) {
            if (isPaired) {
                Button(
                    onClick = { sessionCoordinator.unpair() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Unpair Device")
                }
            }
        }
    }
}
