package dev.silver.shell

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.silver.shell.ui.SilverTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val autostart = intent?.getBooleanExtra("autostart", false) == true
        val initialCommand = intent?.getStringExtra("command")
        setContent {
            SilverTheme {
                ShellScreen(autostart = autostart, initialCommand = initialCommand)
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
fun ShellScreen(autostart: Boolean = false, initialCommand: String? = null) {
    val context = LocalContext.current
    val running by NativeRuntime.running.collectAsStateWithLifecycle()
    val log by NativeRuntime.log.collectAsStateWithLifecycle()
    val logState = rememberLazyListState()
    var command by rememberSaveable { mutableStateOf("") }
    val pendingCommand = rememberSaveable { mutableStateOf(initialCommand) }
    val device = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

    LaunchedEffect(autostart) {
        if (autostart && !running) NativeRuntime.start(context)
    }
    LaunchedEffect(running, pendingCommand.value) {
        val pending = pendingCommand.value
        if (running && !pending.isNullOrBlank()) {
            delay(500)
            if (NativeRuntime.send(pending)) pendingCommand.value = null
        }
    }
    LaunchedEffect(log.size) {
        if (log.isNotEmpty()) logState.animateScrollToItem(log.lastIndex)
    }

    Scaffold(
        modifier = Modifier.imePadding(),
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
                        if (NativeRuntime.send(command)) command = ""
                    },
                    enabled = running && command.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null)
                }
            }
        }
    }
}
