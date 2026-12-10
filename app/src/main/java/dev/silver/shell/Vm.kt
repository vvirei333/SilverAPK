package dev.silver.shell

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

data class VmConfig(
    val memoryMb: Int = 512,
    val kernel: String = "/data/local/tmp/silver/silver.img",
    val disk: String = "",
    val workDir: String = "/data/local/tmp/silver",
)

object VmState {
    val log = MutableStateFlow<List<String>>(emptyList())
    val running = MutableStateFlow(false)

    fun append(line: String) {
        log.update { previous -> (previous + line).takeLast(2000) }
    }

    fun clear() {
        log.value = emptyList()
    }
}

object VmController {
    private const val RUNTIME_VERSION = "dev-0.0.6"
    private var process: Process? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun suBinary(): String =
        listOf("/debug_ramdisk/su", "/system/bin/su", "/system/xbin/su")
            .firstOrNull { File(it).exists() }
            ?: "su"

    fun start(context: Context, config: VmConfig) {
        if (process?.isAlive == true) return
        VmState.clear()
        VmState.running.value = true
        scope.launch {
            try {
                stageRuntime(context, config.workDir)
                stagePrep()
                val script = installScript(context, config.workDir)
                File(config.workDir).mkdirs()
                val command = buildString {
                    append("cd ").append(config.workDir).append(" && ")
                    append("CONFIRM=1 ")
                    append("SILVER_DIR=").append(config.workDir).append(' ')
                    append("MEM_MB=").append(config.memoryMb).append(' ')
                    append("KERNEL=").append(config.kernel).append(' ')
                    if (config.disk.isNotBlank()) {
                        append("DISK=").append(config.disk).append(' ')
                    }
                    append("sh ").append(script.absolutePath).append(" --run")
                }
                VmState.append("\$ su -c \"$command\"")
                val builder = ProcessBuilder(suBinary(), "-c", command)
                builder.redirectErrorStream(true)
                val started = builder.start()
                process = started
                started.inputStream.bufferedReader().forEachLine { line -> VmState.append(line) }
                val code = started.waitFor()
                VmState.append("[exit $code]")
            } catch (throwable: Throwable) {
                VmState.append("error: ${throwable.message ?: throwable.javaClass.simpleName}")
            } finally {
                process = null
                VmState.running.value = false
            }
        }
    }

    fun stop() {
        val running = process
        process = null
        VmState.running.value = false
        if (running != null) {
            runCatching { running.destroy() }
        }
        scope.launch {
            runCatching {
                ProcessBuilder(suBinary(), "-c", "pkill -f 'crosvm.*silver'")
                    .redirectErrorStream(true)
                    .start()
                    .waitFor(3, TimeUnit.SECONDS)
            }
        }
    }

    /** Gunyah needs shmem THP and the host-share GKI module before a VM starts. */
    private fun stagePrep() {
        runCatching {
            ProcessBuilder(
                suBinary(),
                "-c",
                "echo advise > /sys/kernel/mm/transparent_hugepage/shmem_enabled 2>/dev/null || true",
            ).redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS)
        }
        runCatching {
            val command =
                "if [ ! -e /dev/gunyah_share ]; then " +
                    "for ko in /data/local/tmp/silver/usr/lib/modules/android14-6.1/*.ko; do " +
                    "[ -e \"\$ko\" ] && insmod \"\$ko\" 2>/dev/null; done; fi"
            ProcessBuilder(suBinary(), "-c", command)
                .redirectErrorStream(true).start().waitFor(20, TimeUnit.SECONDS)
        }
    }

    /** Loads the bundled runtime and Gunyah prerequisites (safe to call often). */
    fun prepare(context: Context) {
        stageRuntime(context, "/data/local/tmp/silver")
        stagePrep()
    }

    /** Extracts the bundled crosvm runtime once, so no external VM app is needed. */
    private fun stageRuntime(context: Context, workDir: String) {
        val marker = rootExec("cat '$workDir/usr/.runtime-version' 2>/dev/null").trim()
        if (marker == RUNTIME_VERSION && rootFileExists("$workDir/usr/bin/crosvm")) return
        VmState.append("staging bundled crosvm runtime...")
        val command =
            "mkdir -p '$workDir' && tar xzf - -C '$workDir' && " +
                "chmod -R 755 '$workDir/usr/bin' '$workDir/usr/lib' 2>/dev/null"
        val installer = ProcessBuilder(suBinary(), "-c", command)
            .redirectErrorStream(true)
            .start()
        context.assets.open("runtime.tar.gz").use { input ->
            installer.outputStream.use { output -> input.copyTo(output) }
        }
        val text = installer.inputStream.bufferedReader().readText()
        installer.waitFor(180, TimeUnit.SECONDS)
        rootExec("echo $RUNTIME_VERSION > '$workDir/usr/.runtime-version'")
        if (text.isNotBlank()) VmState.append(text.trim())
    }

    fun rootAvailable(): Boolean = runCatching {
        val probe = ProcessBuilder(suBinary(), "-c", "id").redirectErrorStream(true).start()
        val finished = probe.waitFor(10, TimeUnit.SECONDS)
        val text = probe.inputStream.bufferedReader().readText()
        finished && text.contains("uid=0")
    }.getOrDefault(false)

    /** Runs a shell command as root and returns its combined output. */
    fun rootExec(command: String, timeoutSeconds: Long = 30): String = runCatching {
        val process = ProcessBuilder(suBinary(), "-c", command)
            .redirectErrorStream(true)
            .start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        text
    }.getOrDefault("")

    fun rootFileExists(path: String): Boolean = runCatching {
        val probe = ProcessBuilder(suBinary(), "-c", "test -e '$path' && echo yes")
            .redirectErrorStream(true)
            .start()
        val finished = probe.waitFor(5, TimeUnit.SECONDS)
        val text = probe.inputStream.bufferedReader().readText()
        finished && text.contains("yes")
    }.getOrDefault(false)

    private fun installScript(context: Context, workDir: String): File {
        // App-private files are not readable even for root on this firmware, so
        // the runner is streamed to a shared, root-executable location.
        val target = File(workDir, "run-silver-vm.sh")
        val installer = ProcessBuilder(
            suBinary(),
            "-c",
            "mkdir -p '$workDir' && cat > '${target.absolutePath}' && chmod 755 '${target.absolutePath}'",
        ).redirectErrorStream(true).start()
        context.assets.open("run-silver-vm.sh").use { input ->
            installer.outputStream.use { output -> input.copyTo(output) }
        }
        val output = installer.inputStream.bufferedReader().readText()
        installer.waitFor()
        if (!output.isBlank()) VmState.append(output.trim())
        return target
    }
}

enum class Payload(
    val id: String,
    val titleRes: Int,
    val descRes: Int,
    val kernel: String,
    val disk: String = "",
) {
    Kernel(
        "kernel",
        R.string.payload_kernel_title,
        R.string.payload_kernel_desc,
        "/data/local/tmp/silver/silver.img",
    ),
    Toolbox(
        "toolbox",
        R.string.payload_toolbox_title,
        R.string.payload_toolbox_desc,
        "/data/local/tmp/silver/silver-toolbox.img",
    ),
    Os(
        "os",
        R.string.payload_os_title,
        R.string.payload_os_desc,
        "/data/local/tmp/silver/silver-os.img",
        "/data/local/tmp/silver/silver-sfs.img",
    ),
    Xnu(
        "xnu",
        R.string.payload_xnu_title,
        R.string.payload_xnu_desc,
        "",
    ),
}

data class PreflightItem(val label: String, val ok: Boolean, val detail: String)

object Preflight {
    fun check(kernel: String): List<PreflightItem> {
        val gunyah = File("/dev/gunyah").exists()
        val kvm = File("/dev/kvm").exists()
        val hypervisor = when {
            gunyah -> "Gunyah (/dev/gunyah)"
            kvm -> "KVM (/dev/kvm)"
            else -> "none"
        }
        val droidvm = VmController.rootFileExists("/data/data/cn.classfun.droidvm/usr/bin/crosvm")
        val avf = VmController.rootFileExists("/apex/com.android.virt/bin/crosvm")
        val crosvm = when {
            droidvm -> "DroidVM"
            avf -> "AVF"
            else -> "missing"
        }
        val gunyahShare = VmController.rootFileExists("/dev/gunyah_share")
        val device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) {
            android.os.Build.SOC_MODEL
        } else {
            ""
        }
        return listOf(
            PreflightItem("Device", true, "$device · $soc"),
            PreflightItem(
                "Android",
                android.os.Build.VERSION.SDK_INT >= 34,
                "API ${android.os.Build.VERSION.SDK_INT}",
            ),
            PreflightItem("Root", VmController.rootAvailable(), "Magisk su"),
            PreflightItem("Hypervisor", gunyah || kvm, hypervisor),
            PreflightItem(
                "Gunyah share",
                gunyahShare,
                if (gunyahShare) "/dev/gunyah_share" else "not loaded",
            ),
            PreflightItem("crosvm", droidvm || avf, crosvm),
            PreflightItem("Kernel", VmController.rootFileExists(kernel), kernel),
        )
    }
}
