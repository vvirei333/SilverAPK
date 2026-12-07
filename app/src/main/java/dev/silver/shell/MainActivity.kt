package dev.silver.shell

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.silver.shell.ui.SilverTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SilverTheme {
                ShellScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ShellScreen() {
    val context = LocalContext.current
    val running by VmState.running.collectAsStateWithLifecycle()
    val log by VmState.log.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        scope.launch {
            snackbar.showSnackbar(if (granted) "Notifications enabled" else "Notifications stay off")
        }
    }

    var memoryMb by rememberSaveable { mutableIntStateOf(512) }
    var kernel by rememberSaveable { mutableStateOf("/data/local/tmp/silver/silver.img") }
    var disk by rememberSaveable { mutableStateOf("") }
    var payload by rememberSaveable { mutableIntStateOf(0) }
    var root by remember { mutableStateOf<Boolean?>(null) }
    var showConfirm by remember { mutableStateOf(false) }
    var preflight by remember { mutableStateOf<List<PreflightItem>>(emptyList()) }
    var firmwareBusy by remember { mutableStateOf(false) }
    var firmwareProgress by remember { mutableFloatStateOf(0f) }
    var firmwareStatus by remember { mutableStateOf<String?>(null) }
    var profileAt by remember { mutableStateOf(DeviceProfile.collectedAt(context)) }
    var profileBusy by remember { mutableStateOf(false) }
    var showProfileConsent by rememberSaveable {
        mutableStateOf(!DeviceProfile.consented(context))
    }
    var showProfileDelete by remember { mutableStateOf(false) }
    var gpuInfo by remember { mutableStateOf<GpuInfo?>(null) }
    var gpuVersion by remember { mutableStateOf(GpuRepository.installedVersion(context)) }
    var gpuBusy by remember { mutableStateOf(false) }
    var gpuProgress by remember { mutableFloatStateOf(0f) }
    var gpuStatus by remember { mutableStateOf<String?>(null) }
    var showGpuDelete by remember { mutableStateOf(false) }

    val collectProfile: () -> Unit = {
        if (root != true) {
            scope.launch { snackbar.showSnackbar("Root (Magisk su) is required") }
        } else {
            scope.launch {
                profileBusy = true
                try {
                    withContext(Dispatchers.IO) { DeviceProfile.collect(context) }
                    profileAt = DeviceProfile.collectedAt(context)
                    snackbar.showSnackbar("Device profile saved")
                } catch (throwable: Throwable) {
                    snackbar.showSnackbar("Profile failed: ${throwable.message ?: "unknown error"}")
                } finally {
                    profileBusy = false
                }
            }
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val logState = rememberLazyListState()

    LaunchedEffect(Unit) {
        root = withContext(Dispatchers.IO) { VmController.rootAvailable() }
        gpuInfo = withContext(Dispatchers.IO) { GpuRepository.detect() }
    }
    LaunchedEffect(payload, kernel) {
        preflight = withContext(Dispatchers.IO) { Preflight.check(kernel) }
    }
    val payloadName = stringResource(Payload.entries[payload].titleRes)
    val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    val hypervisor = preflight.firstOrNull { it.label == "Hypervisor" }
        ?.detail?.substringBefore(" (") ?: "VM"
    LaunchedEffect(log.size) {
        if (log.isNotEmpty()) logState.animateScrollToItem(log.lastIndex)
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("WerewolfOS") },
                subtitle = { Text("$deviceName · $hypervisor / crosvm") },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                StatusCard(
                    running = running,
                    root = root,
                    device = deviceName,
                    hypervisor = hypervisor,
                    onGrantRoot = {
                        scope.launch {
                            root = withContext(Dispatchers.IO) { VmController.rootAvailable() }
                        }
                    },
                    onStart = {
                        when {
                            payload == Payload.Xnu.ordinal -> scope.launch {
                                snackbar.showSnackbar("Darwin/XNU track: research image not published yet")
                            }
                            root != true -> scope.launch {
                                snackbar.showSnackbar("Root (Magisk su) is required")
                            }
                            Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS,
                                ) != PackageManager.PERMISSION_GRANTED -> {
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            else -> showConfirm = true
                        }
                    },
                    onStop = { VmService.stop(context) },
                )
            }
            item {
                BootMenuCard(
                    selected = payload,
                    onSelect = { index ->
                        payload = index
                        val chosen = Payload.entries[index]
                        if (chosen.kernel.isNotEmpty()) kernel = chosen.kernel
                        disk = chosen.disk
                    },
                )
            }
            item {
                FirmwareCard(
                    busy = firmwareBusy,
                    progress = firmwareProgress,
                    status = firmwareStatus,
                    onInstall = {
                        if (payload == Payload.Xnu.ordinal) {
                            firmwareStatus = "No XNU firmware yet"
                        } else {
                            scope.launch {
                                firmwareBusy = true
                                firmwareProgress = 0f
                                firmwareStatus = "Checking GitHub releases…"
                                try {
                                    val (image, sfs) = withContext(Dispatchers.IO) {
                                        FirmwareRepository.install(
                                            context,
                                            BuildConfig.FIRMWARE_MANIFEST_URL,
                                            Payload.entries[payload].id,
                                        ) { progress, name ->
                                            firmwareProgress = progress
                                            firmwareStatus = name
                                        }
                                    }
                                    kernel = image.absolutePath
                                    disk = sfs?.absolutePath ?: ""
                                    firmwareStatus = "Installed ${image.name}"
                                } catch (throwable: Throwable) {
                                    firmwareStatus = "Failed: ${throwable.message ?: "unknown error"}"
                                } finally {
                                    firmwareBusy = false
                                }
                            }
                        }
                    },
                )
            }
            item { PreflightCard(preflight) }
            item {
                DeviceProfileCard(
                    collectedAt = profileAt,
                    busy = profileBusy,
                    onCollect = {
                        DeviceProfile.setConsented(context, true)
                        collectProfile()
                    },
                    onShare = {
                        if (!DeviceProfile.share(context)) {
                            scope.launch { snackbar.showSnackbar("Collect the profile first") }
                        }
                    },
                    onDelete = { showProfileDelete = true },
                )
            }
            item {
                GpuCard(
                    info = gpuInfo,
                    installed = gpuVersion,
                    busy = gpuBusy,
                    progress = gpuProgress,
                    status = gpuStatus,
                    onDelete = { showGpuDelete = true },
                    onInstall = {
                        scope.launch {
                            gpuBusy = true
                            gpuProgress = 0f
                            gpuStatus = "Checking GPU pack…"
                            try {
                                val (version, _) = withContext(Dispatchers.IO) {
                                    GpuRepository.install(
                                        context,
                                        BuildConfig.GPU_MANIFEST_URL,
                                    ) { progress, name ->
                                        gpuProgress = progress
                                        gpuStatus = name
                                    }
                                }
                                gpuVersion = version
                                gpuStatus = "GPU pack $version installed"
                            } catch (throwable: Throwable) {
                                gpuStatus = "Failed: ${throwable.message ?: "unknown error"}"
                            } finally {
                                gpuBusy = false
                            }
                        }
                    },
                )
            }
            item {
                ConfigCard(
                    memoryMb = memoryMb,
                    onMemory = { memoryMb = it },
                    kernel = kernel,
                    onKernel = { kernel = it },
                    disk = disk,
                    onDisk = { disk = it },
                )
            }
            item {
                LogCard(
                    log = log,
                    state = logState,
                    onClear = { VmState.clear() },
                    onExport = {
                        val file = LogExporter.write(
                            context,
                            log,
                            VmConfig(memoryMb = memoryMb, kernel = kernel, disk = disk),
                            payloadName,
                            preflight,
                        )
                        LogExporter.share(context, file)
                        scope.launch { snackbar.showSnackbar("Log: ${file.name}") }
                    },
                )
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    if (showGpuDelete) {
        AlertDialog(
            onDismissRequest = { showGpuDelete = false },
            icon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.gpu_delete_title)) },
            text = { Text(stringResource(R.string.gpu_delete_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showGpuDelete = false
                    scope.launch {
                        withContext(Dispatchers.IO) { GpuRepository.delete(context) }
                        gpuVersion = null
                        gpuStatus = null
                        snackbar.showSnackbar("GPU pack deleted")
                    }
                }) { Text(stringResource(R.string.gpu_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showGpuDelete = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showProfileDelete) {
        AlertDialog(
            onDismissRequest = { showProfileDelete = false },
            icon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.profile_delete_title)) },
            text = { Text(stringResource(R.string.profile_delete_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showProfileDelete = false
                    scope.launch {
                        withContext(Dispatchers.IO) { DeviceProfile.delete(context) }
                        profileAt = null
                        snackbar.showSnackbar("Device profile deleted")
                    }
                }) { Text(stringResource(R.string.profile_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showProfileDelete = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showProfileConsent) {
        AlertDialog(
            onDismissRequest = { showProfileConsent = false },
            title = { Text(stringResource(R.string.profile_consent_title)) },
            text = { Text(stringResource(R.string.profile_consent_body)) },
            confirmButton = {
                TextButton(onClick = {
                    DeviceProfile.setConsented(context, true)
                    showProfileConsent = false
                    collectProfile()
                }) { Text(stringResource(R.string.profile_allow)) }
            },
            dismissButton = {
                TextButton(onClick = { showProfileConsent = false }) {
                    Text(stringResource(R.string.profile_not_now))
                }
            },
        )
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null) },
            title = { Text(stringResource(R.string.start_dialog_title)) },
            text = {
                Text(stringResource(R.string.start_dialog_text))
            },
            confirmButton = {
                TextButton(onClick = {
                    showConfirm = false
                    VmService.start(
                        context,
                        VmConfig(memoryMb = memoryMb, kernel = kernel, disk = disk),
                    )
                    scope.launch { snackbar.showSnackbar("VM starting — see the log") }
                }) { Text(stringResource(R.string.action_start)) }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun StatusCard(
    running: Boolean,
    root: Boolean?,
    device: String,
    hypervisor: String,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onGrantRoot: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(12.dp)
                        .background(
                            if (running) Color(0xFF41D07B) else MaterialTheme.colorScheme.outline,
                            CircleShape,
                        ),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        stringResource(if (running) R.string.status_running else R.string.status_stopped),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "$device · $hypervisor",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.vm_mode),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.weight(1f))
                Surface(
                    shape = CircleShape,
                    color = if (root == false) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    contentColor = if (root == false) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                ) {
                    Text(
                        stringResource(
                            when (root) {
                                true -> R.string.root_yes
                                false -> R.string.root_no
                                null -> R.string.root_unknown
                            }
                        ),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onStart, enabled = !running) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.action_start))
                }
                FilledTonalButton(onClick = onStop, enabled = running) {
                    Icon(Icons.Rounded.Stop, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.action_stop))
                }
            }
            if (root == false) {
                Text(
                    stringResource(R.string.root_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(onClick = onGrantRoot) {
                    Text(stringResource(R.string.action_grant_root))
                }
            }

            HorizontalDivider()
            Text(
                "Runs a local VM on top of Android. No partition is written; " +
                    "the guest uses virtio devices provided by the host.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BootMenuCard(selected: Int, onSelect: (Int) -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.boot_menu),
                style = MaterialTheme.typography.titleMedium,
            )
            Payload.entries.forEachIndexed { index, payload ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onSelect(index) }
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected == index, onClick = null)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            stringResource(payload.titleRes),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stringResource(payload.descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GpuCard(
    info: GpuInfo?,
    installed: String?,
    busy: Boolean,
    progress: Float,
    status: String?,
    onInstall: () -> Unit,
    onDelete: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.gpu_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.gpu_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                when {
                    info == null -> stringResource(R.string.gpu_detecting)
                    info.isAdreno -> "${info.label} · egl=${info.egl.ifBlank { "?" }} · vulkan=${info.vulkan.ifBlank { "?" }}"
                    else -> stringResource(R.string.gpu_none)
                },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
            if (busy) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            Text(
                status ?: installed?.let { stringResource(R.string.gpu_installed, it) }
                    ?: stringResource(R.string.gpu_idle),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onInstall, enabled = !busy) {
                    Icon(Icons.Rounded.Download, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.gpu_install))
                }
                if (installed != null) {
                    TextButton(onClick = onDelete, enabled = !busy) {
                        Icon(Icons.Rounded.Delete, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.gpu_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceProfileCard(
    collectedAt: String?,
    busy: Boolean,
    onCollect: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.profile_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.profile_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (busy) {
                    stringResource(R.string.profile_working)
                } else {
                    collectedAt?.let { stringResource(R.string.profile_collected, it) }
                        ?: stringResource(R.string.profile_missing)
                },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCollect, enabled = !busy) {
                    Icon(Icons.Rounded.Download, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(
                            if (collectedAt == null) R.string.profile_collect else R.string.profile_refresh
                        )
                    )
                }
                if (collectedAt != null) {
                    FilledTonalButton(onClick = onShare) {
                        Icon(Icons.Rounded.Share, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.profile_share))
                    }
                    TextButton(onClick = onDelete) {
                        Icon(Icons.Rounded.Delete, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.profile_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun FirmwareCard(
    busy: Boolean,
    progress: Float,
    status: String?,
    onInstall: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.firmware), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.firmware_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (busy) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Text(
                status ?: stringResource(R.string.firmware_idle),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
            Button(onClick = onInstall, enabled = !busy) {
                Icon(Icons.Rounded.Download, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_download_update))
            }
        }
    }
}

@Composable
private fun PreflightCard(items: List<PreflightItem>) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.preflight),
                style = MaterialTheme.typography.titleMedium,
            )
            items.forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(10.dp)
                            .background(
                                if (item.ok) Color(0xFF41D07B) else MaterialTheme.colorScheme.error,
                                CircleShape,
                            ),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        item.label,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.width(110.dp),
                    )
                    Text(
                        item.detail,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfigCard(
    memoryMb: Int,
    onMemory: (Int) -> Unit,
    kernel: String,
    onKernel: (String) -> Unit,
    disk: String,
    onDisk: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.advanced), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(if (expanded) R.string.action_hide else R.string.action_show))
                }
            }
            if (!expanded) {
                Text(
                    "$memoryMb MB · $kernel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.guest_memory), style = MaterialTheme.typography.bodyMedium)
                Text("$memoryMb MB", style = MaterialTheme.typography.labelLarge)
            }
            Slider(
                value = memoryMb.toFloat(),
                onValueChange = { onMemory(it.toInt()) },
                valueRange = 512f..4096f,
                steps = 6,
            )

            OutlinedTextField(
                value = kernel,
                onValueChange = onKernel,
                label = { Text(stringResource(R.string.kernel_image)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = disk,
                onValueChange = onDisk,
                label = { Text(stringResource(R.string.sfs_disk)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()
            Text(
                "Backend: Gunyah · crosvm (DroidVM)",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "adb push Image /data/local/tmp/silver/silver.img",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LogCard(
    log: List<String>,
    state: androidx.compose.foundation.lazy.LazyListState,
    onClear: () -> Unit,
    onExport: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.serial_log), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onExport) {
                    Icon(Icons.Rounded.Share, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_export))
                }
                TextButton(onClick = onClear) {
                    Icon(Icons.Rounded.DeleteSweep, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_clear))
                }
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 360.dp),
            ) {
                if (log.isEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(
                            stringResource(R.string.log_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        state = state,
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        itemsIndexed(log) { _, line ->
                            Text(
                                line,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
