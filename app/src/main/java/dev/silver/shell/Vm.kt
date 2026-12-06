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
    val memoryMb: Int = 1024,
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
    private var process: Process? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context, config: VmConfig) {
        if (process?.isAlive == true) return
        VmState.clear()
        VmState.running.value = true
        scope.launch {
            try {
                val script = installScript(context)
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
                val builder = ProcessBuilder("su", "-c", command)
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
                ProcessBuilder("su", "-c", "pkill -f 'crosvm.*silver'")
                    .redirectErrorStream(true)
                    .start()
                    .waitFor(3, TimeUnit.SECONDS)
            }
        }
    }

    fun rootAvailable(): Boolean = runCatching {
        val probe = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
        val finished = probe.waitFor(3, TimeUnit.SECONDS)
        val text = probe.inputStream.bufferedReader().readText()
        finished && text.contains("uid=0")
    }.getOrDefault(false)

    private fun installScript(context: Context): File {
        val target = File(context.filesDir, "run-silver-vm.sh")
        context.assets.open("run-silver-vm.sh").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        target.setExecutable(true, false)
        return target
    }
}
