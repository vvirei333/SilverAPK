package dev.silver.shell

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class GpuInfo(val model: String, val egl: String, val vulkan: String) {
    val isAdreno: Boolean =
        model.contains("adreno", ignoreCase = true) || egl.contains("adreno", ignoreCase = true)

    val label: String
        get() = model.ifBlank { egl }.ifBlank { "GPU" }.trim()
}

/**
 * Qualcomm Adreno packs for guest/host GPU acceleration.
 *
 * The APK only stages verified files; wiring the pack into a crosvm `--gpu`
 * invocation is the next phase. Until a pack is published the download reports
 * the HTTP error instead of pretending to have installed something.
 */
object GpuRepository {
    fun detect(): GpuInfo {
        val out = VmController.rootExec(
            "cat /sys/class/kgsl/kgsl-3d0/gpu_model 2>/dev/null; echo; " +
                "getprop ro.hardware.egl; getprop ro.hardware.vulkan",
        ).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        return GpuInfo(
            model = out.getOrNull(0).orEmpty(),
            egl = out.getOrNull(1).orEmpty(),
            vulkan = out.getOrNull(2).orEmpty(),
        )
    }

    fun installedVersion(context: Context): String? {
        val version = File(directory(context), "version.txt")
        return if (version.isFile) version.readText().trim().ifBlank { null } else null
    }

    fun delete(context: Context): Boolean {
        val directory = directory(context)
        val removed = directory.listFiles()?.map { it.delete() }?.any { it } ?: false
        directory.delete()
        return removed
    }

    fun directory(context: Context): File =
        File(context.getExternalFilesDir(null), "gpu").apply { mkdirs() }

    fun install(
        context: Context,
        manifestUrl: String,
        onProgress: (Float, String) -> Unit,
    ): Pair<String, List<File>> {
        val root = JSONObject(fetch(manifestUrl))
        val version = root.optString("version", "?")
        val files = root.getJSONArray("files")
        if (files.length() == 0) throw IOException("GPU pack has no files")
        val directory = directory(context)
        val total = (0 until files.length()).sumOf { files.getJSONObject(it).getLong("size") }
        var done = 0L
        val installed = buildList {
            for (index in 0 until files.length()) {
                val asset = FirmwareRepository.asset(files.getJSONObject(index))
                val file = FirmwareRepository.download(asset, directory) { current ->
                    onProgress(
                        ((done + current).toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f),
                        asset.file,
                    )
                }
                done += asset.size
                add(file)
            }
        }
        File(directory, "version.txt").writeText(version)
        onProgress(1f, "ready")
        return version to installed
    }

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "WerewolfOS")
        connection.instanceFollowRedirects = true
        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("HTTP ${connection.responseCode}")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
