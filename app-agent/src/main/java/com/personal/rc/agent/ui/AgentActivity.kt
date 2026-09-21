package com.personal.rc.agent.ui

import android.content.Intent
import android.os.Build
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.personal.rc.agent.service.AgentForegroundService
import com.personal.rc.agent.service.AgentServiceState
import com.personal.rc.storage.TrustStore

class AgentActivity : ComponentActivity() {

    private lateinit var trustStore: TrustStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        trustStore = TrustStore(applicationContext)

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
}

@Composable
fun AgentScreen(
    trustStore: TrustStore,
    onUnpair: () -> Unit
) {
    val serviceState by AgentForegroundService.serviceState.collectAsState()
    val activeSasCode by AgentForegroundService.activeSasCode.collectAsState()
    val isPaired by trustStore.isPairedFlow.collectAsState()
    val pinnedPeerName by trustStore.pinnedPeerNameFlow.collectAsState()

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
                text = "Remote Control Agent",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Phase 1 - Cryptographic Pairing Engine",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.Gray
            )

            Spacer(modifier = Modifier.height(32.dp))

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
