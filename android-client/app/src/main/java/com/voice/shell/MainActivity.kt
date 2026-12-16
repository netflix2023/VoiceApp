package com.voice.shell

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.voice.shell.audio.AudioInputPreference
import com.voice.shell.service.ShellState
import com.voice.shell.service.VoiceForegroundService
import com.voice.shell.service.VoiceServiceController
import com.voice.shell.wake.ShellMode
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    VoiceDiagnosticScreen(modifier = Modifier.padding(innerPadding))
                }
            }
        }
    }
}

@Composable
fun VoiceDiagnosticScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var controller by remember { mutableStateOf<VoiceServiceController?>(null) }
    var missingPermissions by remember { mutableStateOf(findMissingPermissions(context)) }
    var selectedMode by remember { mutableStateOf(ShellMode.IDLE_WAKE) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        missingPermissions = findMissingPermissions(context)
    }

    DisposableEffect(context, lifecycleOwner) {
        var isBound = false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val binder = service as? VoiceForegroundService.LocalBinder ?: return
                controller = binder.controller()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                controller = null
            }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    val intent = Intent(context, VoiceForegroundService::class.java)
                    isBound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                }
                Lifecycle.Event.ON_RESUME -> {
                    missingPermissions = findMissingPermissions(context)
                }
                Lifecycle.Event.ON_STOP -> {
                    if (isBound) {
                        runCatching { context.unbindService(connection) }
                        isBound = false
                    }
                    controller = null
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (isBound) {
                runCatching { context.unbindService(connection) }
                isBound = false
            }
            controller = null
        }
    }

    val state by controller?.state?.collectAsState() ?: remember { mutableStateOf(ShellState()) }
    val hasRecordPermission = !missingPermissions.contains(Manifest.permission.RECORD_AUDIO)

    VoiceShellHome(
        state = state,
        missingPermissions = missingPermissions,
        selectedMode = if (state.isServiceRunning) state.mode else selectedMode,
        isBound = controller != null,
        onGrantPermissions = {
            permissionLauncher.launch(requiredPhase1Permissions())
        },
        onToggleService = {
            if (state.isServiceRunning) {
                VoiceForegroundService.stop(context)
            } else if (!hasRecordPermission) {
                permissionLauncher.launch(requiredPhase1Permissions())
            } else {
                VoiceForegroundService.start(context, selectedMode)
            }
        },
        onSelectMode = { mode ->
            selectedMode = mode
            scope.launch { controller?.setMode(mode) }
        },
        onSelectInputPreference = { pref ->
            controller?.setPreferredInput(pref)
        },
        onManualWake = {
            controller?.triggerManualWake()
        },
        onPushToTalkChange = { active ->
            scope.launch { controller?.setPushToTalk(active) }
        },
        onTriggerBargeIn = {
            controller?.triggerBargeIn()
        },
        onRunEchoLoopback = {
            if (!hasRecordPermission) {
                permissionLauncher.launch(requiredPhase1Permissions())
            } else {
                scope.launch { controller?.runEchoLoopback(3_000L) }
            }
        },
        onToggleLoopbackOnWake = { enabled ->
            controller?.setLoopbackOnWake(enabled)
        },
        modifier = modifier,
    )
}

@Composable
fun VoiceShellHome(
    state: ShellState,
    missingPermissions: List<String>,
    selectedMode: ShellMode,
    isBound: Boolean,
    onGrantPermissions: () -> Unit,
    onToggleService: () -> Unit,
    onSelectMode: (ShellMode) -> Unit,
    onSelectInputPreference: (AudioInputPreference) -> Unit,
    onManualWake: () -> Unit,
    onPushToTalkChange: (Boolean) -> Unit,
    onTriggerBargeIn: () -> Unit,
    onRunEchoLoopback: () -> Unit,
    onToggleLoopbackOnWake: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Voice Shell Diagnostic",
            style = MaterialTheme.typography.headlineSmall,
        )

        if (missingPermissions.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Missing permissions: ${missingPermissions.joinToString { it.substringAfterLast('.') }}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = onGrantPermissions) {
                        Text("Grant Permissions")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Service: ${if (state.isServiceRunning) "Running (Foreground)" else "Stopped"}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "Mode: ${state.mode.name} · Phase: ${state.phase.name}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Wake Phrase: \"Hey Jarvis\" (offline openWakeWord)",
                    style = MaterialTheme.typography.bodySmall,
                )
                val routeKind = if (state.activeInput.isBluetoothActive) "Bluetooth" else "Phone/Local"
                Text(
                    text = "Mic Route: ${state.activeInput.label} ($routeKind)",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Capturing: ${state.isCapturing} · Media Ducked: ${state.isMediaDucked}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = "VAD Level: ${(state.vadLevel * 100).toInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                )
                LinearProgressIndicator(
                    progress = { state.vadLevel.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.lastError != null) {
                    Text(
                        text = "Error: ${state.lastError}",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        Button(
            onClick = onToggleService,
            modifier = Modifier.fillMaxWidth(),
            colors = if (state.isServiceRunning) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.buttonColors()
            },
        ) {
            Text(if (state.isServiceRunning) "Stop Foreground Service" else "Start Foreground Service")
        }

        Text("Mic Route Preference", style = MaterialTheme.typography.labelLarge)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AudioInputPreference.entries.forEach { pref ->
                FilterChip(
                    selected = state.inputPreference == pref,
                    onClick = { onSelectInputPreference(pref) },
                    enabled = isBound,
                    label = {
                        Text(
                            when (pref) {
                                AudioInputPreference.AUTO -> "Auto"
                                AudioInputPreference.BLUETOOTH_ONLY -> "Bluetooth"
                                AudioInputPreference.BUILTIN_MIC -> "Phone Mic"
                            },
                        )
                    },
                )
            }
        }

        Text("Operating Mode", style = MaterialTheme.typography.labelLarge)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ShellMode.entries.chunked(2).forEach { rowModes ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowModes.forEach { mode ->
                        FilterChip(
                            selected = selectedMode == mode,
                            onClick = { onSelectMode(mode) },
                            label = { Text(mode.name) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (selectedMode == ShellMode.PUSH_TO_TALK) {
                var pressed by remember { mutableStateOf(false) }
                Surface(
                    color = if (pressed) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .pointerInput(isBound, state.isServiceRunning) {
                            detectTapGestures(
                                onPress = {
                                    if (!isBound || !state.isServiceRunning) return@detectTapGestures
                                    pressed = true
                                    onPushToTalkChange(true)
                                    try {
                                        tryAwaitRelease()
                                    } finally {
                                        pressed = false
                                        onPushToTalkChange(false)
                                    }
                                },
                            )
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = if (pressed) "Release to Send" else "Hold to Talk",
                            color = if (pressed) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                        )
                    }
                }
            } else {
                OutlinedButton(
                    onClick = onManualWake,
                    enabled = isBound && state.isServiceRunning && state.mode == ShellMode.IDLE_WAKE,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Manual Wake")
                }
            }

            Button(
                onClick = onTriggerBargeIn,
                enabled = isBound && state.isServiceRunning,
                modifier = Modifier.weight(1f),
            ) {
                Text("Barge-In")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("3-Second Echo Loopback", style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = onRunEchoLoopback,
                    enabled = isBound && !state.isLoopbackActive,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.isLoopbackActive) "Loopback Running..." else "Run 3s Echo Loopback")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Wake triggers 3s loopback (lock-screen test)",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Switch(
                        checked = state.loopbackOnWake,
                        onCheckedChange = onToggleLoopbackOnWake,
                        enabled = isBound,
                    )
                }
            }
        }
    }
}

private fun requiredPhase1Permissions(): Array<String> = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_CONNECT)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}.toTypedArray()

private fun findMissingPermissions(context: Context): List<String> =
    requiredPhase1Permissions().filter { permission ->
        ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
    }

@Preview(showBackground = true)
@Composable
fun VoiceShellHomePreview() {
    MaterialTheme {
        VoiceShellHome(
            state = ShellState(),
            missingPermissions = emptyList(),
            selectedMode = ShellMode.IDLE_WAKE,
            isBound = true,
            onGrantPermissions = {},
            onToggleService = {},
            onSelectMode = {},
            onSelectInputPreference = {},
            onManualWake = {},
            onPushToTalkChange = {},
            onTriggerBargeIn = {},
            onRunEchoLoopback = {},
            onToggleLoopbackOnWake = {},
        )
    }
}
