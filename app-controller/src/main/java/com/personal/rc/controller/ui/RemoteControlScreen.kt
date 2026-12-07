package com.personal.rc.controller.ui

import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.personal.rc.controller.service.ControllerForegroundService
import com.personal.rc.controller.session.ControllerSessionCoordinator
import com.personal.rc.controller.video.H264SurfaceDecoder
import com.personal.rc.protocol.model.ControlGlobalAction
import kotlinx.coroutines.launch
import kotlin.math.hypot

@Composable
fun RemoteControlScreen(sessionCoordinator: ControllerSessionCoordinator) {
    val screenConfig by sessionCoordinator.screenConfigFlow.collectAsState()
    val isRecording by sessionCoordinator.isRecordingFlow.collectAsState()
    val recordingDurationSec by sessionCoordinator.recordingDurationSecFlow.collectAsState()
    val vaultSyncStatus by sessionCoordinator.vaultSyncStatusFlow.collectAsState()
    val decoder = remember { H264SurfaceDecoder() }
    val scope = rememberCoroutineScope()

    var surfaceBoxSize by remember { mutableStateOf(IntSize.Zero) }
    var showTextDialog by remember { mutableStateOf(false) }
    var textToSend by remember { mutableStateOf("") }
    var showKillDialog by remember { mutableStateOf(false) }

    LaunchedEffect(decoder) {
        sessionCoordinator.incomingVideoFrames.collect { frameBytes ->
            decoder.feedFrame(frameBytes)
        }
    }

    LaunchedEffect(screenConfig) {
        screenConfig?.let { config ->
            decoder.updateConfig(config)
        }
    }

    DisposableEffect(decoder) {
        onDispose {
            decoder.release()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            val activeConfig = screenConfig
            val aspect = if (activeConfig != null && activeConfig.height > 0) {
                activeConfig.width.toFloat() / activeConfig.height.toFloat()
            } else {
                9f / 16f
            }

            val fittedWidth: Dp
            val fittedHeight: Dp
            if (maxWidth / maxHeight > aspect) {
                fittedHeight = maxHeight
                fittedWidth = maxHeight * aspect
            } else {
                fittedWidth = maxWidth
                fittedHeight = maxWidth / aspect
            }

            Box(
                modifier = Modifier
                    .size(fittedWidth, fittedHeight)
                    .onSizeChanged { surfaceBoxSize = it }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startPos = down.position
                            var lastPos = startPos
                            val startTimeMs = System.currentTimeMillis()

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                if (change == null || !change.pressed) {
                                    if (change != null) {
                                        lastPos = change.position
                                    }
                                    break
                                }
                                lastPos = change.position
                                change.consume()
                            }

                            val boxWidth = surfaceBoxSize.width.toFloat()
                            val boxHeight = surfaceBoxSize.height.toFloat()
                            if (boxWidth > 0f && boxHeight > 0f) {
                                val startX = (startPos.x / boxWidth).coerceIn(0.0f, 1.0f)
                                val startY = (startPos.y / boxHeight).coerceIn(0.0f, 1.0f)
                                val endX = (lastPos.x / boxWidth).coerceIn(0.0f, 1.0f)
                                val endY = (lastPos.y / boxHeight).coerceIn(0.0f, 1.0f)

                                val distancePx = hypot(
                                    lastPos.x - startPos.x,
                                    lastPos.y - startPos.y
                                )
                                if (distancePx < viewConfiguration.touchSlop) {
                                    sessionCoordinator.sendTap(startX, startY)
                                } else {
                                    val elapsed = (System.currentTimeMillis() - startTimeMs)
                                        .coerceIn(50L, 5_000L)
                                    sessionCoordinator.sendSwipe(
                                        startX = startX,
                                        startY = startY,
                                        endX = endX,
                                        endY = endY,
                                        durationMs = elapsed
                                    )
                                }
                            }
                        }
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(holder: SurfaceHolder) {
                                    decoder.attachSurface(holder.surface)
                                }

                                override fun surfaceChanged(
                                    holder: SurfaceHolder,
                                    format: Int,
                                    width: Int,
                                    height: Int
                                ) {
                                    decoder.attachSurface(holder.surface)
                                }

                                override fun surfaceDestroyed(holder: SurfaceHolder) {
                                    decoder.detachSurface()
                                }
                            })
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            if (activeConfig == null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xCC1E1E1E)),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(20.dp)
                    ) {
                        Text(
                            text = "Waiting for Agent screen stream...",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(onClick = { sessionCoordinator.sendScreenStreamControl(start = true) }) {
                            Text("Request Stream")
                        }
                    }
                }
            }

            if (isRecording) {
                Surface(
                    color = Color(0xCCD32F2F),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp)
                ) {
                    Text(
                        text = "● REC ${ControllerForegroundService.formatDuration(recordingDurationSec)}",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            if (vaultSyncStatus != null) {
                Surface(
                    color = Color(0xCC1565C0),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp)
                ) {
                    Text(
                        text = vaultSyncStatus ?: "",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }

        Surface(
            color = Color(0xFF1C1C1E),
            contentColor = Color.White,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { sessionCoordinator.sendGlobalAction(ControlGlobalAction.ACTION_BACK) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                IconButton(onClick = { sessionCoordinator.sendGlobalAction(ControlGlobalAction.ACTION_HOME) }) {
                    Icon(Icons.Default.Home, contentDescription = "Home")
                }
                IconButton(onClick = { sessionCoordinator.sendGlobalAction(ControlGlobalAction.ACTION_RECENTS) }) {
                    Icon(Icons.Default.Apps, contentDescription = "Recents")
                }
                IconButton(onClick = { sessionCoordinator.sendGlobalAction(ControlGlobalAction.ACTION_NOTIFICATIONS) }) {
                    Icon(Icons.Default.Notifications, contentDescription = "Notifications")
                }
                IconButton(onClick = { showTextDialog = true }) {
                    Icon(Icons.Default.Keyboard, contentDescription = "Type Text")
                }
                Surface(
                    color = if (isRecording) Color(0xFFD32F2F) else Color(0xFF3A3A3C),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.clickable {
                        if (isRecording) {
                            sessionCoordinator.stopRecording()
                        } else {
                            sessionCoordinator.startRecording()
                        }
                    }
                ) {
                    Text(
                        text = if (isRecording) "■ STOP" else "● REC",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
                IconButton(onClick = { sessionCoordinator.disconnectSession() }) {
                    Icon(Icons.Default.Close, contentDescription = "Disconnect")
                }
                IconButton(onClick = { showKillDialog = true }) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = "Emergency Kill Switch",
                        tint = Color(0xFFFF5252)
                    )
                }
            }
        }
    }

    if (showTextDialog) {
        AlertDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text("Send Text Input") },
            text = {
                Column {
                    OutlinedTextField(
                        value = textToSend,
                        onValueChange = { textToSend = it },
                        label = { Text("Text for focused Agent field") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        sessionCoordinator.sendText(textToSend)
                        textToSend = ""
                        showTextDialog = false
                    }
                ) {
                    Text("Send")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { sessionCoordinator.sendKey(KeyEvent.KEYCODE_DEL) }) {
                        Text("Del")
                    }
                    OutlinedButton(onClick = { showTextDialog = false }) {
                        Text("Close")
                    }
                }
            }
        )
    }

    if (showKillDialog) {
        AlertDialog(
            onDismissRequest = { showKillDialog = false },
            title = { Text("EMERGENCY KILL SWITCH") },
            text = {
                Text("This will send a signed emergency command to the Agent to terminate sessions, wipe all keys, and unpair both devices.")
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
}
