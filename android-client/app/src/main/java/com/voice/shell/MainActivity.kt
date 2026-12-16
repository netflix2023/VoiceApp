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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.voice.shell.audio.AudioInputPreference
import com.voice.shell.network.ConnectionState
import com.voice.shell.service.ShellState
import com.voice.shell.service.TranscriptEntry
import com.voice.shell.service.VoiceForegroundService
import com.voice.shell.service.VoiceServiceController
import com.voice.shell.wake.ShellMode
import com.voice.shell.wake.VoicePhase
import kotlinx.coroutines.launch

private const val PREFS_NAME = "voice_shell_prefs"
private const val PREF_SERVER_URL = "server_url"
private const val PREF_AUTH_TOKEN = "auth_token"

private val VOICE_PROFILES = listOf(
    "assistant" to "Thalia",
    "coach" to "Orion",
    "concise_ops" to "Apollo",
)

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
    val prefs = remember(context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    var controller by remember { mutableStateOf<VoiceServiceController?>(null) }
    var missingPermissions by remember { mutableStateOf(findMissingPermissions(context)) }
    var selectedMode by remember { mutableStateOf(ShellMode.IDLE_WAKE) }
    var serverUrl by remember {
        mutableStateOf(
            prefs.getString(PREF_SERVER_URL, null).orEmpty()
                .ifBlank { BuildConfig.VOICEAPP_SERVER_URL },
        )
    }
    var authToken by remember {
        mutableStateOf(
            prefs.getString(PREF_AUTH_TOKEN, null).orEmpty()
                .ifBlank { BuildConfig.VOICEAPP_TOKEN },
        )
    }
    var textDraft by remember { mutableStateOf("") }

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
        serverUrl = serverUrl,
        authToken = authToken,
        textDraft = textDraft,
        isBound = controller != null,
        onGrantPermissions = {
            permissionLauncher.launch(requiredPhase1Permissions())
        },
        onServerUrlChange = { updated ->
            serverUrl = updated
            prefs.edit().putString(PREF_SERVER_URL, updated).apply()
        },
        onAuthTokenChange = { updated ->
            authToken = updated
            prefs.edit().putString(PREF_AUTH_TOKEN, updated).apply()
        },
        onToggleConnection = {
            if (state.connectionState == ConnectionState.DISCONNECTED) {
                val cleanUrl = serverUrl.trim()
                val cleanToken = authToken.trim().ifBlank { null }
                serverUrl = cleanUrl
                authToken = cleanToken.orEmpty()
                prefs.edit()
                    .putString(PREF_SERVER_URL, cleanUrl)
                    .putString(PREF_AUTH_TOKEN, cleanToken.orEmpty())
                    .apply()
                if (cleanUrl.isNotEmpty()) {
                    controller?.connectServer(cleanUrl, cleanToken)
                }
            } else {
                controller?.disconnectServer()
            }
        },
        onSelectVoice = { voiceId ->
            controller?.setVoice(voiceId)
        },
        onTextDraftChange = { textDraft = it },
        onSendTextInput = {
            if (controller?.sendTextInput(textDraft) == true) {
                textDraft = ""
            }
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
    serverUrl: String,
    authToken: String,
    textDraft: String,
    isBound: Boolean,
    onGrantPermissions: () -> Unit,
    onServerUrlChange: (String) -> Unit,
    onAuthTokenChange: (String) -> Unit,
    onToggleConnection: () -> Unit,
    onSelectVoice: (String) -> Unit,
    onTextDraftChange: (String) -> Unit,
    onSendTextInput: () -> Unit,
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
            text = "Voice Shell Bridge",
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

        ServerConnectionCard(
            connectionState = state.connectionState,
            serverUrl = serverUrl,
            authToken = authToken,
            isBound = isBound,
            onServerUrlChange = onServerUrlChange,
            onAuthTokenChange = onAuthTokenChange,
            onToggleConnection = onToggleConnection,
        )

        ServiceStatusCard(state = state)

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

        Text("Voice Profile", style = MaterialTheme.typography.labelLarge)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VOICE_PROFILES.forEach { (id, label) ->
                FilterChip(
                    selected = state.voiceId == id,
                    onClick = { onSelectVoice(id) },
                    enabled = isBound,
                    label = { Text("$label ($id)") },
                )
            }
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

        ActionControlsRow(
            state = state,
            selectedMode = selectedMode,
            isBound = isBound,
            onManualWake = onManualWake,
            onPushToTalkChange = onPushToTalkChange,
            onTriggerBargeIn = onTriggerBargeIn,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = textDraft,
                onValueChange = onTextDraftChange,
                label = { Text("Message (Silent / text test)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = onSendTextInput,
                enabled = isBound &&
                    state.connectionState == ConnectionState.CONNECTED &&
                    textDraft.isNotBlank(),
            ) {
                Text("Send")
            }
        }

        TranscriptsCard(
            thinkingSummary = state.thinkingSummary,
            transcripts = state.transcripts,
        )

        EchoLoopbackCard(
            state = state,
            isBound = isBound,
            onRunEchoLoopback = onRunEchoLoopback,
            onToggleLoopbackOnWake = onToggleLoopbackOnWake,
        )
    }
}

@Composable
private fun ServerConnectionCard(
    connectionState: ConnectionState,
    serverUrl: String,
    authToken: String,
    isBound: Boolean,
    onServerUrlChange: (String) -> Unit,
    onAuthTokenChange: (String) -> Unit,
    onToggleConnection: () -> Unit,
) {
    var showToken by remember { mutableStateOf(false) }
    val isConnected = connectionState != ConnectionState.DISCONNECTED

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Modal / Brain Server", style = MaterialTheme.typography.titleMedium)
                Surface(
                    color = when (connectionState) {
                        ConnectionState.CONNECTED -> MaterialTheme.colorScheme.primaryContainer
                        ConnectionState.CONNECTING,
                        ConnectionState.RECONNECTING -> MaterialTheme.colorScheme.tertiaryContainer
                        ConnectionState.DISCONNECTED -> MaterialTheme.colorScheme.surfaceVariant
                    },
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = connectionState.name,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            OutlinedTextField(
                value = serverUrl,
                onValueChange = onServerUrlChange,
                label = { Text("WebSocket URL") },
                placeholder = { Text("wss://<modal-host>/ws/voice") },
                singleLine = true,
                enabled = !isConnected,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = authToken,
                onValueChange = onAuthTokenChange,
                label = { Text("Bearer Token (optional)") },
                singleLine = true,
                enabled = !isConnected,
                visualTransformation = if (showToken) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    TextButton(onClick = { showToken = !showToken }) {
                        Text(if (showToken) "Hide" else "Show")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = onToggleConnection,
                enabled = isBound && (isConnected || serverUrl.isNotBlank()),
                colors = if (isConnected) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (isConnected) "Disconnect" else "Connect")
            }
        }
    }
}

@Composable
private fun ServiceStatusCard(state: ShellState) {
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
}

@Composable
private fun ActionControlsRow(
    state: ShellState,
    selectedMode: ShellMode,
    isBound: Boolean,
    onManualWake: () -> Unit,
    onPushToTalkChange: (Boolean) -> Unit,
    onTriggerBargeIn: () -> Unit,
) {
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
}

@Composable
private fun TranscriptsCard(
    thinkingSummary: String?,
    transcripts: List<TranscriptEntry>,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(transcripts.size, transcripts.lastOrNull()?.text) {
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Live Transcript & Status", style = MaterialTheme.typography.titleMedium)

            if (!thinkingSummary.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = thinkingSummary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 80.dp, max = 220.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (transcripts.isEmpty()) {
                    Text(
                        text = "No conversation turns yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    transcripts.forEach { entry ->
                        val prefix = if (entry.role == "user") "You" else "Agent"
                        val suffix = if (entry.isFinal) "" else " ..."
                        Text(
                            text = "$prefix: ${entry.text}$suffix",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (entry.role == "user") FontWeight.Medium else FontWeight.Normal,
                            fontStyle = if (entry.isFinal) FontStyle.Normal else FontStyle.Italic,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EchoLoopbackCard(
    state: ShellState,
    isBound: Boolean,
    onRunEchoLoopback: () -> Unit,
    onToggleLoopbackOnWake: (Boolean) -> Unit,
) {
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
                    text = "Wake triggers 3s loopback (offline diagnostic)",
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
            state = ShellState(
                isServiceRunning = true,
                connectionState = ConnectionState.CONNECTED,
                phase = VoicePhase.SPEAKING,
                thinkingSummary = "Recalled 2 memories",
                transcripts = listOf(
                    TranscriptEntry("user", "Hey Jarvis, what's on my list?", true),
                    TranscriptEntry("assistant", "Checking your notes now", false),
                ),
            ),
            missingPermissions = emptyList(),
            selectedMode = ShellMode.IDLE_WAKE,
            serverUrl = "wss://example.modal.run/ws/voice",
            authToken = "secret",
            textDraft = "",
            isBound = true,
            onGrantPermissions = {},
            onServerUrlChange = {},
            onAuthTokenChange = {},
            onToggleConnection = {},
            onSelectVoice = {},
            onTextDraftChange = {},
            onSendTextInput = {},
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
