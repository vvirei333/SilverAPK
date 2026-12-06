package dev.silver.shell

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Reads the parts of this device that kernel and OS bring-up need (SoC, live
 * device tree, memory map, partition table, relevant /dev nodes) and stores
 * them locally as a profile. Nothing is uploaded by the collector; sharing is
 * an explicit user action from the UI.
 *
 * The app never asks for an account, IMEI, serial number or advertising id.
 * Collection only runs after the first-launch consent dialog.
 */
object DeviceProfile {
    private const val PREFS = "werewolf"
    private const val CONSENT_KEY = "profile_consent"
    private const val COLLECTED_KEY = "profile_collected_at"

    private val props = listOf(
        "ro.product.manufacturer",
        "ro.product.model",
        "ro.product.device",
        "ro.product.name",
        "ro.board.platform",
        "ro.boot.hardware",
        "ro.boot.hardware.variant",
        "ro.hardware.egl",
        "ro.hardware.vulkan",
        "ro.opengles.version",
        "ro.soc.manufacturer",
        "ro.soc.model",
        "ro.build.version.release",
        "ro.build.version.sdk",
        "ro.build.fingerprint",
        "ro.kernel.version",
        "ro.hypervisor.version",
        "ro.boot.hypervisor.vm.supported",
    )

    fun consented(context: Context): Boolean = prefs(context).getBoolean(CONSENT_KEY, false)

    fun setConsented(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(CONSENT_KEY, value).apply()
    }

    fun collectedAt(context: Context): String? =
        prefs(context).getString(COLLECTED_KEY, null)

    fun file(context: Context): File = File(directory(context), "profile.json")

    fun deviceTreeNode(context: Context): File = File(directory(context), "device-tree.dtb")

    private fun directory(context: Context): File =
        File(context.getExternalFilesDir(null), "device").apply { mkdirs() }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun share(context: Context): Boolean {
        val profile = file(context)
        if (!profile.isFile) return false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", profile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "WerewolfOS device profile")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share device profile"))
        return true
    }

    /** Removes the local profile and forgets consent, so the next collection asks again. */
    fun delete(context: Context): Boolean {
        val removed = listOf(file(context), deviceTreeNode(context))
            .map { it.exists() && it.delete() }
            .any { it }
        prefs(context).edit()
            .remove(COLLECTED_KEY)
            .putBoolean(CONSENT_KEY, false)
            .apply()
        return removed
    }

    fun collect(context: Context): File {
        val directory = directory(context)
        val fdt = deviceTreeNode(context)
        val command = buildString {
            append("echo '#props'; ")
            props.forEach { append("echo \"$it=\$(getprop $it)\"; ") }
            append("echo '#uname'; uname -a; ")
            append("echo '#kernel'; cat /proc/version; ")
            append("echo '#cmdline'; cat /proc/cmdline 2>&1; ")
            append("echo '#cpu'; sed -n '1,48p' /proc/cpuinfo; ")
            append("echo '#memory'; sed -n '1,24p' /proc/meminfo; ")
            append("echo '#interrupts'; cat /proc/interrupts; ")
            append("echo '#pci'; ")
            append("for d in /sys/bus/pci/devices/*; do [ -e \"\$d\" ] || continue; ")
            append("printf '%s ' \"\${d##*/}\"; ")
            append("cat \"\$d/vendor\" \"\$d/device\" \"\$d/class\" 2>/dev/null | tr '\\n' ' '; echo; done; ")
            append("echo '#platform'; ls /sys/bus/platform/devices 2>&1; ")
            append("echo '#classes'; for c in drm graphics input net thermal dma_heap iommu; do ")
            append("echo \"[\$c]\"; ls /sys/class/\$c 2>&1; done; ")
            append("echo '#modules'; lsmod 2>&1 | head -200; ")
            append("echo '#chardev'; cat /proc/devices; ")
            append("echo '#partitions'; cat /proc/partitions; ")
            append("echo '#mounts'; df -h / /data /system 2>&1; ")
            append("echo '#devnodes'; ")
            append("for d in /dev/gunyah /dev/gunyah_share /dev/kvm /dev/udmabuf ")
            append("/dev/dri /dev/dma_heap /dev/vhost-vsock; do ")
            append("ls -ld \"\$d\" 2>&1; done; ")
            append("echo '#gpu'; ")
            append("cat /sys/class/kgsl/kgsl-3d0/gpu_model 2>&1; ")
            append("cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>&1; ")
            append("cat /sys/class/kgsl/kgsl-3d0/gpu_available_frequencies 2>&1; ")
            append("ls /sys/class/kgsl/kgsl-3d0/devfreq 2>&1; ")
            append("ls /vendor/lib64/egl 2>&1; ")
            append("ls /vendor/lib64/hw/vulkan.* 2>&1; ")
            append("echo '#tree'; ")
            append("cat /proc/device-tree/model 2>&1 | tr '\\0' ' '; echo; ")
            append("cat /proc/device-tree/compatible 2>&1 | tr '\\0' ' '; echo; ")
            append("rm -f '${fdt.absolutePath}'; ")
            append("cp /sys/firmware/fdt '${fdt.absolutePath}' 2>&1 || ")
            append("echo 'no /sys/firmware/fdt'; ")
            append("ls -l '${fdt.absolutePath}' 2>&1")
        }
        val output = VmController.rootExec(command)

        val sections = linkedMapOf<String, StringBuilder>()
        var current: StringBuilder? = null
        output.lineSequence().forEach { line ->
            if (line.startsWith("#")) {
                current = StringBuilder().also { sections[line.removePrefix("#").trim()] = it }
            } else {
                current?.appendLine(line)
            }
        }

        val collectedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val json = JSONObject()
        json.put("schema", 1)
        json.put("collected_at", collectedAt)
        json.put("build_manufacturer", Build.MANUFACTURER)
        json.put("build_model", Build.MODEL)
        json.put("build_device", Build.DEVICE)
        json.put("build_sdk", Build.VERSION.SDK_INT)
        if (Build.VERSION.SDK_INT >= 31) json.put("build_soc", Build.SOC_MODEL)
        json.put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
        sections.forEach { (name, value) ->
            json.put(name, value.toString().trim())
        }
        val file = file(context)
        file.writeText(json.toString(2))
        prefs(context).edit().putString(COLLECTED_KEY, collectedAt).apply()
        return file
    }
}
