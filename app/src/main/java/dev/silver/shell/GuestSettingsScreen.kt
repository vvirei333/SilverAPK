package dev.silver.shell

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GuestSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var internetAllowed by remember { mutableStateOf(GuestSettings.internetAllowed(context)) }
    var guestBluetooth by remember { mutableStateOf(GuestSettings.bluetooth(context)) }
    var guestRam by remember { mutableStateOf(GuestSettings.ramMb(context)) }
    var appliedRam by remember { mutableStateOf(GuestSettings.ramMb(context)) }
    var guestCommand by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Unit) { GuestSettings.write(context) }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("Guest settings") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Host → guest",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Internet from host", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (internetAllowed) "host restricted_networking_mode=0 (guest sockets allowed)"
                        else "blocked by host restricted_networking_mode=1",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = internetAllowed,
                    onCheckedChange = { checked ->
                        val ok = GuestSettings.setHostInternetAllowed(context, checked)
                        if (ok) internetAllowed = checked
                        else scope.launch {
                            snackbar.showSnackbar(
                                "Grant WRITE_SECURE_SETTINGS: adb shell pm grant dev.silver.shell android.permission.WRITE_SECURE_SETTINGS",
                            )
                        }
                    },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Bluetooth in guest", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "guest bluetooth_on setting shared from host",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = guestBluetooth,
                    onCheckedChange = {
                        guestBluetooth = it
                        GuestSettings.setBluetooth(context, it)
                    },
                )
            }
            Text(
                "Guest RAM limit: " + if (guestRam <= 0) "auto" else "$guestRam MB" +
                    if (guestRam == appliedRam) "" else " (restart AOSP to apply)",
                style = MaterialTheme.typography.bodyLarge,
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(0 to "Auto", 1024 to "1 GB", 1536 to "1.5 GB", 2048 to "2 GB", 3072 to "3 GB", 4096 to "4 GB")
                    .forEach { (mb, label) ->
                        TextButton(onClick = {
                            guestRam = mb
                            GuestSettings.setRamMb(context, mb)
                            appliedRam = GuestSettings.ramMb(context)
                        }) {
                            Text(
                                if (guestRam == mb) "[$label]" else label,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
            }
            Text(
                "Brightness, font scale, night mode, volume, wifi/mobile flags and battery are mirrored from host automatically.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Guest console",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 8.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = guestCommand,
                    onValueChange = { guestCommand = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("launch pkg/.Act, back, home, tree ...") },
                )
                FilledTonalButton(
                    onClick = {
                        GuestSettings.sendGuestCommand(context, guestCommand)
                        guestCommand = ""
                    },
                    enabled = guestCommand.isNotBlank(),
                ) {
                    Text("Send")
                }
            }
            Text(
                "Commands: launch <component>, close, back, home, recents, tree [depth], dump, hot [N], queue/killthread <prefix>, tap x,y, mirror on|off, gpu, gpuleaf [show].",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
