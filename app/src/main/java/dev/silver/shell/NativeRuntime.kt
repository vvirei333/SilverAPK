package dev.silver.shell

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * Native, no-VM Silver runtime host.
 *
 * `libskernel.so` is a PIE helper packaged in the APK's nativeLibraryDir. It
 * loads a static Silver ELF at low VA and intercepts its Silver `svc #0`
 * calls with a seccomp SIGSYS bridge; Bionic/runtime code stays in high VA,
 * so Android's own Linux syscalls keep working. The guest process is an
 * ordinary child of the app sandbox — no crosvm/Gunyah and no root needed.
 */
object NativeRuntime {
    private const val TAG = "SilverAPK"
    private const val ASSET_DIR = "silver"
    private const val SHELL_ASSET = "silvershell"
    private val PROGRAM_ASSETS = listOf(
        "ls", "cat", "echo", "say", "utils", "sl", "silverd", "scout", "net_driver",
        "net_server", "howler",
    )
    private const val RUNTIME_VERSION = "skernel-0.11"
    private const val MAX_LOG_LINES = 4000

    val log = MutableStateFlow<List<String>>(emptyList())
    val running = MutableStateFlow(false)
    val aospRunning = MutableStateFlow(false)
    val sessionName = MutableStateFlow<String?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    private var writer: OutputStream? = null
    private var sessionFile: File? = null
    private var aospProcess: Process? = null
    private var aospLogThread: Thread? = null
    @Volatile private var aospWanted = false

    private val ansi = Regex("\u001B(?:\\[[0-9;?]*[ -/]*[@-~]|\\][^\u0007]*(?:\u0007|\u001B\\\\)|[()][A-Z0-9])")

    fun append(line: String) {
        val clean = sanitize(line)
        if (clean.isEmpty()) return
        Log.i(TAG, clean.take(1000))
        log.update { previous -> (previous + clean).takeLast(MAX_LOG_LINES) }
        LogWriter.append(sessionFile, clean.take(2000))
    }

    fun clear() {
        log.value = emptyList()
    }

    fun skernelFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libskernel.so")

    fun shellFile(context: Context): File = File(
        File(context.filesDir, "silver").apply { mkdirs() },
        SHELL_ASSET,
    )

    fun programsDir(context: Context): File =
        File(File(context.filesDir, "silver"), "progs").apply { mkdirs() }

    fun prepare(context: Context): Result<Pair<File, File>> = runCatching {
        val skernel = skernelFile(context)
        if (!skernel.isFile) error("libskernel.so is missing from nativeLibraryDir")
        if (!skernel.canExecute()) skernel.setExecutable(true)

        val shell = shellFile(context)
        val asset = context.assets.open("$ASSET_DIR/$SHELL_ASSET")
        val marker = File(shell.parentFile, ".$SHELL_ASSET.version")
        if (!shell.isFile || !marker.isFile || marker.readText() != RUNTIME_VERSION) {
            val part = File(shell.parentFile, "$SHELL_ASSET.part")
            asset.use { input -> part.outputStream().use { output -> input.copyTo(output) } }
            if (shell.exists()) shell.delete()
            if (!part.renameTo(shell)) error("cannot stage Silver shell binary")
            marker.writeText(RUNTIME_VERSION)
        }
        shell.setReadable(true, true)

        val programs = programsDir(context)
        val progMarker = File(programs.parentFile, ".programs.version")
        if (!progMarker.isFile || progMarker.readText() != RUNTIME_VERSION) {
            PROGRAM_ASSETS.forEach { name ->
                val target = File(programs, name)
                val part = File(programs, "$name.part")
                context.assets.open("$ASSET_DIR/$name").use { input ->
                    part.outputStream().use { output -> input.copyTo(output) }
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) error("cannot stage Silver utility $name")
                target.setReadable(true, true)
            }
            progMarker.writeText(RUNTIME_VERSION)
        }
        // Program 3 (`howl`) is the same Silver shell ELF, staged as a service
        // asset so silverd can spawn and supervise the interactive shell.
        val howl = File(programs, "howl")
        if (!howl.isFile || howl.length() != shell.length()) {
            val part = File(programs, "howl.part")
            shell.inputStream().use { input -> part.outputStream().use { output -> input.copyTo(output) } }
            if (howl.exists()) howl.delete()
            if (!part.renameTo(howl)) error("cannot stage Silver howl service")
            howl.setReadable(true, true)
        }
        val init = File(programs, "silverd")
        if (!init.isFile) error("silverd asset is missing from programs directory")
        skernel to init
    }

    fun start(context: Context) {
        if (process?.isAlive == true) return
        clear()
        running.value = true
        scope.launch {
            try {
                val session = LogWriter.newSession(context)
                sessionFile = session
                sessionName.value = session.name
                LogWriter.header(session, "runtime", RUNTIME_VERSION)
                LogWriter.header(session, "package", context.packageName)
                val (skernel, init) = prepare(context).getOrThrow()
                val root = File(context.filesDir, "root").apply { mkdirs() }
                File(root, "sfs").mkdirs()
                File(root, "tmp").mkdirs()
                val readme = File(root, "sfs/readme.txt")
                if (!readme.isFile) {
                    readme.writeText("WerewolfOS native Silver shell running in SilverAPK (no VM).\n")
                }
                File(root, "sfs/aosp-host.txt").writeText(hostAospSnapshot(context))
                File(root, "sfs/host-ack.txt").writeText("# host command acks\n")
                listOf("fbprobe", "aospcmd", "keyprobe").forEach { name ->
                    runCatching {
                        val probe = File(root, "sfs/$name")
                        context.assets.open("silver/$name").use { input ->
                            probe.outputStream().use { output -> input.copyTo(output) }
                        }
                        probe.setReadable(true, true)
                    }
                }
                val helloDex = File(context.filesDir, "hello_aosp.dex")
                val bootDex = File(context.filesDir, "framework_boot.dex")
                val serviceDex = File(context.filesDir, "service_probe.dex")
                val publishDex = File(context.filesDir, "publish_probe.dex")
                val localBootDex = File(context.filesDir, "local_bootstrap_probe.dex")
                val localStubsDex = File(context.filesDir, "local_bootstrap_stubs.dex")
                listOf(
                    "hello_aosp.dex" to helloDex,
                    "framework_boot.dex" to bootDex,
                    "service_probe.dex" to serviceDex,
                    "publish_probe.dex" to publishDex,
                    "local_bootstrap_probe.dex" to localBootDex,
                    "local_bootstrap_stubs.dex" to localStubsDex,
                ).forEach { (name, target) ->
                    runCatching {
                        if (target.exists()) target.setWritable(true, true)
                        context.assets.open("silver/$name").use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        }
                        target.setReadable(true, true)
                        target.setWritable(false, false)
                    }
                }
                File(context.filesDir, "dalvik-cache").mkdirs()
                val display = File(root, "dev/display")
                display.parentFile?.mkdirs()
                java.io.RandomAccessFile(display, "rw").use { raf ->
                    val needed = HostSurfaceView.MIRROR_FILE_SIZE.toLong()
                    if (raf.length() < needed) raf.setLength(needed)
                    raf.seek(0)
                    raf.write(ByteArray(32))
                    for (off in listOf(0x80000L, 0x90000L, 0xA0000L, 0xB0000L)) {
                        raf.seek(off)
                        raf.write(ByteArray(16))
                    }
                }
                LogWriter.header(session, "root", root.absolutePath)
                LogWriter.header(session, "init", init.absolutePath)
                append("log: Download/WerewolfOS is the export target; session ${session.name}")
                append("native: launching silverd init (skernel, no VM)")
                append("native: ${init.absolutePath}")
                val builder = ProcessBuilder(skernel.absolutePath, init.absolutePath)
                    .directory(context.filesDir)
                    .redirectErrorStream(true)
                builder.environment()["SKERNEL_ROOT"] = root.absolutePath
                builder.environment()["SKERNEL_PROGS"] = programsDir(context).absolutePath
                val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
                val metrics = context.resources.displayMetrics
                builder.environment()["SKERNEL_LINUX_DATA"] = context.filesDir.absolutePath
                builder.environment()["CLASSPATH"] = listOf(helloDex, bootDex, serviceDex, publishDex, localBootDex)
                    .joinToString(":") { it.absolutePath }
                builder.environment()["SKERNEL_PLATFORM"] =
                    "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} " +
                    "(${android.os.Build.DEVICE}) / Android ${android.os.Build.VERSION.RELEASE} " +
                    "(${android.os.Build.DISPLAY}) / " +
                    "${metrics.widthPixels}x${metrics.heightPixels} @ ${metrics.densityDpi}dpi / $abi"
                val started = builder.start()
                process = started
                writer = started.outputStream
                append("[started]")
                val reader = Thread({
                    runCatching {
                        started.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            lines.forEach { append(it) }
                        }
                    }.onFailure { append("reader: ${it.message}") }
                }, "silver-runtime-reader")
                reader.isDaemon = true
                reader.start()
                val code = started.waitFor()
                append("[exit $code]")
            } catch (throwable: Throwable) {
                append("error: ${throwable.message ?: throwable.javaClass.simpleName}")
            } finally {
                runCatching { writer?.close() }
                writer = null
                process = null
                running.value = false
            }
        }
    }

    /** Sends one line to the guest shell. Returns false when not running. */
    fun send(line: String): Boolean {
        val out = writer ?: return false
        return runCatching {
            out.write((line.trimEnd('\r', '\n') + "\r").toByteArray(Charsets.UTF_8))
            out.flush()
            append("howl> $line")
            true
        }.getOrDefault(false)
    }

    fun stop() {
        val current = process
        process = null
        running.value = false
        runCatching { writer?.close() }
        writer = null
        if (current != null) {
            append("[stop requested]")
            current.destroy()
            if (!current.waitFor(500, TimeUnit.MILLISECONDS)) current.destroyForcibly()
        }
    }

    private fun stageAospFile(context: Context, assetName: String, target: File, readOnly: Boolean = true) {
        val part = File(target.parentFile, "$assetName.part")
        context.assets.open("$ASSET_DIR/$assetName").use { input ->
            part.outputStream().use { output -> input.copyTo(output) }
        }
        if (target.exists()) {
            target.setWritable(true, true)
            target.delete()
        }
        if (!part.renameTo(target)) error("cannot stage $assetName")
        target.setReadable(true, false)
        if (readOnly) target.setWritable(false, false)
    }

    private fun stageGuestApps(context: Context): File {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val root = File(context.filesDir, "guest-apks")
        val dir = File(root, version.toString()).apply { mkdirs() }
        val apkNames = listOf(
            "SystemUI.apk", "Launcher3QuickStep.apk", "Settings.apk", "Jelly.apk", "LatinIME.apk",
            "PackageInstaller.apk", "DocumentsUI.apk", "SettingsProvider.apk", "NetworkStack.apk",
            "InputDevices.apk", "SettingsIntelligence.apk", "Dialer.apk", "Contacts.apk", "ContactsProvider.apk", "TeleService.apk",
            "Telecom.apk", "DownloadProvider.apk", "DownloadProviderUi.apk", "ExternalStorageProvider.apk",
            "MediaProviderLegacy.apk", "webview.apk",
        )
        for (name in apkNames) {
            val target = File(dir, name)
            if (target.isFile && !target.canWrite() && target.length() > 0) continue
            val part = File.createTempFile(name, ".part", dir)
            try {
                part.outputStream().use { out ->
                    check(part.setReadOnly())
                    context.assets.open("$ASSET_DIR/guest-apps/$name").use { it.copyTo(out) }
                }
                check(part.renameTo(target)) { "Cannot publish $name" }
            } finally { part.delete() }
        }
        root.listFiles()?.filter { it != dir && it.name.toLongOrNull() != null }?.forEach { it.deleteRecursively() }
        return dir
    }

    private fun stageGuestFramework(context: Context): File {
        val dir = File(context.filesDir, "guest-framework").apply { mkdirs() }
        for (name in listOf("services.jar", "classes2.dex", "classes3.dex", "org.lineageos.platform.jar")) {
            val target = File(dir, name)
            val part = File(dir, "$name.part")
            part.delete()
            part.outputStream().use { out ->
                check(part.setReadOnly())
                context.assets.open("$ASSET_DIR/framework/$name").use { it.copyTo(out) }
            }
            check(part.renameTo(target)) { "Cannot publish guest $name" }
        }
        append("aosp: crDroid services and Lineage platform staged from APK")
        return dir
    }

    /** Stages and starts the real AOSP SystemServer/SystemUI stack in the app
     *  sandbox via app_process64 (the same probe used on the Realme device). */
    fun startAosp(context: Context) {
        if (aospProcess?.isAlive == true || aospWanted) return
        aospWanted = true
        aospRunning.value = true
        scope.launch {
            var unexpectedRestarts = 0
            while (aospWanted) {
            val attemptStartMs = android.os.SystemClock.elapsedRealtime()
            var exitCode = -1
            try {
                val files = context.filesDir
                val session = LogWriter.newSession(context)
                sessionFile = session
                sessionName.value = session.name
                LogWriter.header(session, "aosp", "SystemServerProbe")
                LogWriter.header(session, "package", context.packageName)
                LogWriter.header(session, "device", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
                append("aosp: staging probe, patches and host stub library")
                stageAospFile(context, "system_server_probe.dex", File(files, "system_server_probe.dex"))
                stageAospFile(context, "doublecheck_patch.dex", File(files, "doublecheck_patch.dex"))
                stageAospFile(context, "sui_patch.dex", File(files, "sui_patch.dex"))
                stageAospFile(context, "local_bootstrap_stubs.dex", File(files, "local_bootstrap_stubs.dex"))
                stageAospFile(context, "libsilver_aosp_stubs.so", File(files, "libsilver_aosp_stubs.so"))
                val framework = stageGuestFramework(context)
                val guestApps = stageGuestApps(context)
                runCatching {
                    val display = File(files, "root/dev/display")
                    display.parentFile?.mkdirs()
                    java.io.RandomAccessFile(display, "rw").use { raf ->
                        val need = HostSurfaceView.MIRROR_FILE_SIZE.toLong()
                        if (raf.length() < need) raf.setLength(need)
                    }
                }
                val cp = listOf(
                    "${files.absolutePath}/system_server_probe.dex",
                    "$framework/services.jar",
                    "$framework/classes2.dex",
                    "$framework/classes3.dex",
                    "$framework/org.lineageos.platform.jar",
                    "/apex/com.android.configinfrastructure/javalib/service-configinfrastructure.jar",
                    "/apex/com.android.configinfrastructure/javalib/framework-configinfrastructure.jar",
                    "/apex/com.android.art/javalib/service-art.jar",
                    "/apex/com.android.crashrecovery/javalib/service-crashrecovery.jar",
                    "/apex/com.android.permission/javalib/service-permission.jar",
                    "/apex/com.android.permission/javalib/framework-permission-s.jar",
                    "${files.absolutePath}/local_bootstrap_stubs.dex",
                    "/apex/com.android.adservices/javalib/service-sdksandbox.jar",
                    "/apex/com.android.adservices/javalib/service-adservices.jar",
                    "/apex/com.android.ondevicepersonalization/javalib/service-ondevicepersonalization.jar",
                    "/apex/com.android.appsearch/javalib/service-appsearch.jar",
                    "/apex/com.android.compos/javalib/service-compos.jar",
                    "/apex/com.android.media/javalib/service-media-s.jar",
                    "/apex/com.android.healthfitness/javalib/service-healthfitness.jar",
                    "/apex/com.android.virt/javalib/service-virtualization.jar",
                ).joinToString(":")
                runCatching { File(files, "root/sfs/guest-ready").delete() }
                val ramMb = GuestSettings.ramMb(context.applicationContext)
                GuestSettings.write(context.applicationContext)
                val probeCmd = mutableListOf(
                    "/system/bin/app_process64",
                    "-Xhidden-api-policy:disabled",
                )
                if (ramMb > 0) probeCmd.add("-Xmx${ramMb}m")
                probeCmd.add("/system/bin")
                probeCmd.add("SystemServerProbe")
                if (ramMb > 0) append("aosp: guest RAM limit -Xmx${ramMb}m")
                val builder = ProcessBuilder(probeCmd)
                    .directory(files)
                    .redirectErrorStream(true)
                val env = builder.environment()
                env["NATIVE_LIB_DIR"] = context.applicationInfo.nativeLibraryDir
                env["PROBE_STUB_LIB"] = File(files, "libsilver_aosp_stubs.so").absolutePath
                env["ANDROID_DATA"] = files.absolutePath
                env["GUEST_APKS"] = guestApps.absolutePath
                env["CLASSPATH"] = cp
                val started = builder.start()
                aospProcess = started
                append("aosp: started app_process64 SystemServerProbe")
                val reader = Thread({
                    runCatching {
                        started.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            lines.forEach { line -> append(line) }
                        }
                    }.onFailure { append("aosp reader: ${it.message}") }
                }, "aosp-probe-reader")
                reader.isDaemon = true
                aospLogThread = reader
                reader.start()
                val code = started.waitFor()
                exitCode = code
                append("aosp: probe exited rc=$code")
                runCatching { File(files, "root/sfs/guest-ready").delete() }
            } catch (throwable: Throwable) {
                append("aosp error: ${throwable.message ?: throwable.javaClass.simpleName}")
            } finally {
                aospProcess = null
            }
            if (!aospWanted) break
            val ranMs = android.os.SystemClock.elapsedRealtime() - attemptStartMs
            if (ranMs > 20000L) unexpectedRestarts = 0
            unexpectedRestarts++
            if (unexpectedRestarts > 8) {
                append("aosp: auto-restart limit reached, halting")
                aospWanted = false
                break
            }
            append("aosp: probe exited unexpectedly rc=$exitCode after ${ranMs}ms; auto-restart #$unexpectedRestarts in 1.5s")
            runCatching { File(context.filesDir, "root/sfs/guest-ready").delete() }
            try { kotlinx.coroutines.delay(1500L) } catch (_: Throwable) {}
            }
            aospProcess = null
            aospWanted = false
            aospRunning.value = false
        }
    }

    fun stopAosp() {
        aospWanted = false
        val current = aospProcess
        aospProcess = null
        aospRunning.value = false
        if (current != null) {
            append("aosp: stop requested")
            current.destroy()
            if (!current.waitFor(500, TimeUnit.MILLISECONDS)) current.destroyForcibly()
        }
    }

    fun exportLog(context: Context): Result<LogWriter.ExportResult> =
        LogWriter.export(context, sessionFile, log.value)

    fun shareLog(context: Context): Result<LogWriter.ExportResult> =
        LogWriter.share(context, sessionFile, log.value)

    fun copyLog(context: Context): Boolean =
        LogWriter.copy(context, sessionFile, log.value)

    /** Host Android/AOSP stack facts exposed to the guest as /sfs/aosp-host.txt. */
    private fun hostAospSnapshot(context: Context): String = buildString {
        val metrics = context.resources.displayMetrics
        appendLine("AOSP host snapshot (Android side -> SilverAPK -> Silver guest)")
        appendLine("device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE})")
        appendLine("build=${android.os.Build.DISPLAY} release=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT}")
        appendLine("abi=${android.os.Build.SUPPORTED_ABIS.joinToString(",")}")
        appendLine("display=${metrics.widthPixels}x${metrics.heightPixels} densityDpi=${metrics.densityDpi}")
        appendLine("cpus=${Runtime.getRuntime().availableProcessors()}")
        runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val mi = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            appendLine("memoryTotalKb=${mi.totalMem / 1024} memoryAvailKb=${mi.availMem / 1024} lowMemory=${mi.lowMemory}")
        }
        runCatching {
            val bm = context.getSystemService(android.os.BatteryManager::class.java)
            if (bm != null) {
                val capacity = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                appendLine("batteryCapacity=$capacity")
            }
        }
        runCatching {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val transports = buildList {
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true) add("wifi")
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("cellular")
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ethernet")
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) add("vpn")
            }
            appendLine("activeNetworkTransports=${transports.joinToString(",").ifEmpty { "none" }}")
        }
        runCatching {
            val home = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME)
            val resolved = context.packageManager.resolveActivity(home, 0)
            appendLine("homeActivity=${resolved?.activityInfo?.name ?: "unknown"}")
        }
        runCatching {
            val pm = context.packageManager
            val info = pm.getPackageInfo(context.packageName, 0)
            appendLine("hostPackage=${context.packageName} version=${info.versionName ?: "?"}")
        }
    }

    private fun sanitize(raw: String): String {
        val noAnsi = raw.replace(ansi, "")
        // Terminal clear/redraw sequences collapse to nothing; carriage returns
        // would only hide progress or duplicate the same line in a log.
        return noAnsi.replace("\r", "").trimEnd()
    }
}
