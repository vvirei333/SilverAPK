package dev.silver.shell

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LogExporter {
    fun write(
        context: Context,
        log: List<String>,
        config: VmConfig,
        payload: String,
        checks: List<PreflightItem>,
    ): File {
        val directory = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(directory, "silver-$stamp.log")
        file.writeText(
            buildString {
                appendLine("WerewolfOS APK ${BuildConfig.VERSION_NAME}")
                appendLine("time=$stamp device=${Build.MODEL} api=${Build.VERSION.SDK_INT}")
                appendLine(
                    "payload=$payload memory=${config.memoryMb} " +
                        "kernel=${config.kernel} disk=${config.disk}"
                )
                checks.forEach { item ->
                    appendLine("check ${item.label}: ${if (item.ok) "ok" else "FAIL"} (${item.detail})")
                }
                appendLine("--- serial ---")
                log.forEach { appendLine(it) }
            }
        )
        return file
    }

    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share WerewolfOS log"))
    }
}
