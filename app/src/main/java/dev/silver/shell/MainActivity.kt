package dev.silver.shell

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.height
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.silver.shell.ui.SilverTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val commandRequest = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
        val autostart = intent?.getBooleanExtra("autostart", false) == true
        val initialDisplayFullscreen = intent?.getBooleanExtra("display_fullscreen", false) == true
        val initialAosp = intent?.getBooleanExtra("aosp", false) == true
        commandRequest.value = intent?.getStringExtra("command")
        val initialCommand = commandRequest.value
        val exportAfterStart = intent?.getBooleanExtra("export_log", false) == true
        if (exportAfterStart) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                delay(3500)
                val result = NativeRuntime.exportLog(applicationContext)
                Log.i(
                    "SilverAPK",
                    "export-check: " + (result.getOrNull()?.relativePath
                        ?: result.exceptionOrNull()?.toString()),
                )
            }
        }
        setContent {
            SilverTheme {
                ShellScreen(
                    autostart = autostart,
                    initialCommand = commandRequest.value ?: initialCommand,
                    exportAfterStart = exportAfterStart,
                    initialDisplayFullscreen = initialDisplayFullscreen,
                    initialAosp = initialAosp,
                )
            }
        }
    }

    private val guestKeys = setOf(
        android.view.KeyEvent.KEYCODE_DPAD_UP,
        android.view.KeyEvent.KEYCODE_DPAD_DOWN,
        android.view.KeyEvent.KEYCODE_DPAD_LEFT,
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
        android.view.KeyEvent.KEYCODE_DPAD_CENTER,
        android.view.KeyEvent.KEYCODE_VOLUME_UP,
        android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
    )

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode in guestKeys && HostSharedDevice.enqueueKey(this, event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("autostart", false) && !NativeRuntime.running.value) {
            NativeRuntime.start(applicationContext)
        }
        intent.getStringExtra("command")?.let { command ->
            if (NativeRuntime.running.value) {
                NativeRuntime.send(command)
            } else {
                commandRequest.value = command
            }
        }
    }
}

/**
 * Native WerewolfOS shell. No virtual machine, no root, no hypervisor: the
 * APK's `libskernel.so` loads the static Silver shell ELF at a low virtual
 * address in this app's own sandbox and bridges its Silver syscalls.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShellScreen(
    autostart: Boolean = false,
    initialCommand: String? = null,
    exportAfterStart: Boolean = false,
    initialDisplayFullscreen: Boolean = false,
    initialAosp: Boolean = false,
) {
    val context = LocalContext.current
    val running by NativeRuntime.running.collectAsStateWithLifecycle()
    val aospRunning by NativeRuntime.aospRunning.collectAsStateWithLifecycle()
    val log by NativeRuntime.log.collectAsStateWithLifecycle()
    val session by NativeRuntime.sessionName.collectAsStateWithLifecycle()
    var restrictedNetwork by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            restrictedNetwork = runCatching {
                android.provider.Settings.Global.getInt(
                    context.contentResolver,
                    "restricted_networking_mode",
                    0,
                ) != 0
            }.getOrDefault(false)
            delay(2000)
        }
    }
    val logState = rememberLazyListState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var command by rememberSaveable { mutableStateOf("") }
    val pendingCommand = rememberSaveable { mutableStateOf(initialCommand) }
    var autoExported by rememberSaveable { mutableStateOf(false) }
    var history by remember { mutableStateOf(CommandHistory.load(context)) }
    val sendCommand: (String) -> Boolean = { raw ->
        val text = raw.trimEnd('\r', '\n')
        if (text.isNotEmpty() && NativeRuntime.send(text)) {
            history = CommandHistory.remember(context, text)
            true
        } else {
            false
        }
    }
    val device = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

    LaunchedEffect(autostart) {
        if (autostart && !running) NativeRuntime.start(context)
    }
    LaunchedEffect(initialCommand) {
        if (!initialCommand.isNullOrBlank()) pendingCommand.value = initialCommand
    }
    LaunchedEffect(running, pendingCommand.value) {
        val pending = pendingCommand.value
        if (running && !pending.isNullOrBlank()) {
            // Let silverd bring up net_driver/net_server/howl before the
            // first queued command runs.
            delay(2500)
            if (sendCommand(pending)) pendingCommand.value = null
        }
    }
    LaunchedEffect(log.size) {
        if (log.isNotEmpty()) logState.animateScrollToItem(log.lastIndex)
    }
    LaunchedEffect(exportAfterStart, running, log.size) {
        if (exportAfterStart && running && !autoExported && log.isNotEmpty()) {
            delay(1200)
            autoExported = true
            NativeRuntime.exportLog(context)
                .onSuccess {
                    NativeRuntime.append("export: ${it.relativePath}")
                    snackbar.showSnackbar("Saved to ${it.relativePath}")
                }
                .onFailure {
                    Log.i("SilverAPK", "export auto failed: ${it.message}")
                    snackbar.showSnackbar("Export failed: ${it.message}")
                }
        }
    }

    var displayFullscreen by rememberSaveable { mutableStateOf(initialDisplayFullscreen) }
    val hostActivity = context as? Activity
    BackHandler(enabled = displayFullscreen) { displayFullscreen = false }
    LaunchedEffect(initialAosp) {
        if (initialAosp) {
            NativeRuntime.startAosp(context)
            displayFullscreen = true
        }
    }
    LaunchedEffect(displayFullscreen) {
        val window = hostActivity?.window ?: return@LaunchedEffect
        WindowCompat.setDecorFitsSystemWindows(window, !displayFullscreen)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (displayFullscreen) {
            if (Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    if (displayFullscreen) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx -> HostSurfaceView(ctx).apply { onFullToggle = { displayFullscreen = false } } },
            )
        }
        return
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("WerewolfOS")
                        Text(
                            "$device · Silver native",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(12.dp)
                                .background(
                                    if (running) Color(0xFF41D07B)
                                    else MaterialTheme.colorScheme.outline,
                                    CircleShape,
                                ),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                if (running) "Silver runtime running" else "Silver runtime stopped",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "seccomp bridge · low-VA Silver ELF · app sandbox",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        session?.let { "log: $it · ${log.size} visible lines" }
                            ?: "log: a timestamped session log starts with Start",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { NativeRuntime.start(context) },
                            enabled = !running,
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Start")
                        }
                        FilledTonalButton(
                            onClick = { NativeRuntime.stop() },
                            enabled = running,
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Stop")
                        }
                        TextButton(
                            onClick = { NativeRuntime.clear() },
                            enabled = log.isNotEmpty(),
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Clear")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    NativeRuntime.exportLog(context)
                                        .onSuccess {
                                            snackbar.showSnackbar("Saved to ${it.relativePath}")
                                        }
                                        .onFailure {
                                            snackbar.showSnackbar("Export failed: ${it.message}")
                                        }
                                }
                            },
                            enabled = log.isNotEmpty() || session != null,
                        ) {
                            Icon(Icons.Rounded.SaveAlt, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Export")
                        }
                        TextButton(
                            onClick = {
                                scope.launch {
                                    NativeRuntime.shareLog(context)
                                        .onSuccess { snackbar.showSnackbar("Shared ${it.name}") }
                                        .onFailure {
                                            snackbar.showSnackbar("Share failed: ${it.message}")
                                        }
                                }
                            },
                            enabled = log.isNotEmpty() || session != null,
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Share")
                        }
                        TextButton(
                            onClick = {
                                scope.launch {
                                    if (NativeRuntime.copyLog(context)) {
                                        snackbar.showSnackbar("Log copied to clipboard")
                                    } else {
                                        snackbar.showSnackbar("Nothing to copy yet")
                                    }
                                }
                            },
                            enabled = log.isNotEmpty(),
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Copy")
                        }
                    }
                }
            }

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        if (aospRunning) "AOSP SystemUI stack running" else "AOSP SystemUI stack stopped",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                NativeRuntime.startAosp(context)
                                displayFullscreen = true
                            },
                            enabled = !aospRunning,
                        ) {
                            Text("Start AOSP")
                        }
                        FilledTonalButton(
                            onClick = { NativeRuntime.stopAosp() },
                            enabled = aospRunning,
                        ) {
                            Text("Stop AOSP")
                        }
                    }
                }
            }

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(240.dp),
                    ) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx -> HostSurfaceView(ctx).apply { onFullToggle = { displayFullscreen = true } } },
                        )
                        // PiP overlay: guest keeps running while fullscreen is off; tap preview to expand.
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .clickable { displayFullscreen = true },
                        )
                        Text(
                            "PiP · tap to fullscreen",
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    TextButton(
                        onClick = { displayFullscreen = true },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) {
                        Text("Fullscreen display")
                    }
                }
            }

            if (restrictedNetwork) {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "Restricted networking mode is ON",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            "Android will deny guest socket() calls (dns, wget, ping to hosts). " +
                                "For a network test temporarily run: adb shell settings put global " +
                                "restricted_networking_mode 0, then restore it to 1 afterwards.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            ElevatedCard(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = logState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (log.isEmpty()) {
                        item {
                            Text(
                                "Press Start. The native Silver shell prints its prompt here.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(log.size) { index ->
                        Text(
                            log[index],
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    enabled = running,
                    label = { Text("howl command") },
                )
                FilledTonalButton(
                    onClick = {
                        if (sendCommand(command)) command = ""
                    },
                    enabled = running && command.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null)
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "net",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                listOf(
                    "ping 10.0.2.2",
                    "dns example.com",
                    "wget http://example.com",
                    "ifconfig",
                ).forEach { item ->
                    TextButton(
                        onClick = { sendCommand(item) },
                        enabled = running,
                    ) {
                        Text(
                            item,
                            maxLines = 1,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            if (history.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "recent",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    history.forEach { item ->
                        TextButton(
                            onClick = { command = item },
                        ) {
                            Text(
                                if (item.length > 28) item.take(26) + "…" else item,
                                maxLines = 1,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            } else {
                Spacer(Modifier.size(8.dp))
            }
        }
    }
}
