package dev.silver.shell

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent session logs and export into Android's Documents collection.
 *
 * Every session is appended line-by-line to an app cache file with local
 * timestamps, so a crash or process kill still leaves a readable log. Export
 * publishes the session into `Documents/WerewolfOS/` through MediaStore (no
 * storage permission required on Android 10+) and can share that document
 * directly through the system chooser.
 */
object LogWriter {
    private const val MAX_KEPT_SESSIONS = 12
    private const val FOLDER = "WerewolfOS"

    data class ExportResult(val uri: Uri, val relativePath: String, val name: String)

    private val stampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    }
    private val lineFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }
    private val headerFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)
    }

    fun newSession(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: File(context.filesDir, "documents")
        val dir = File(base, "logs").apply { mkdirs() }
        val name = "silver-${stampFormat.get()!!.format(Date())}.log"
        val file = File(dir, name)
        runCatching {
            file.writeText(
                "WerewolfOS / SilverAPK native runtime log\n" +
                    "started=${headerFormat.get()!!.format(Date())}\n" +
                    "device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} " +
                    "api=${android.os.Build.VERSION.SDK_INT}\n",
            )
        }
        prune(dir)
        return file
    }

    fun append(file: File?, line: String) {
        if (file == null) return
        runCatching {
            synchronized(this) {
                file.appendText("[${lineFormat.get()!!.format(Date())}] $line\n")
            }
        }
    }

    fun header(file: File?, key: String, value: String) {
        if (file == null) return
        runCatching {
            synchronized(this) {
                file.appendText("$key=$value\n")
            }
        }
    }

    fun export(context: Context, sessionFile: File?, fallbackLines: List<String>): Result<ExportResult> =
        runCatching {
            val content = sessionFile?.takeIf { it.isFile && it.length() > 0 }?.readText()
                ?: buildString {
                    append("WerewolfOS / SilverAPK native runtime log\n")
                    fallbackLines.forEach { appendLine(it) }
                }
            val name = "silver-${stampFormat.get()!!.format(Date())}.txt"
            exportBytes(context, name, content.toByteArray(Charsets.UTF_8))
        }

    fun share(context: Context, sessionFile: File?, fallbackLines: List<String>): Result<ExportResult> =
        runCatching {
            val result = export(context, sessionFile, fallbackLines).getOrThrow()
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, result.uri)
                putExtra(Intent.EXTRA_SUBJECT, "WerewolfOS SilverAPK log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "Share WerewolfOS log"))
            result
        }

    fun copy(context: Context, sessionFile: File?, fallbackLines: List<String>): Boolean =
        runCatching {
            val text = sessionFile?.takeIf { it.isFile && it.length() > 0 }?.readText()
                ?: fallbackLines.joinToString("\n")
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("WerewolfOS log", text))
            true
        }.getOrDefault(false)

    private fun exportBytes(context: Context, name: String, bytes: ByteArray): ExportResult {
        // Android 16 MediaStore only allows Download/ for Downloads inserts; the
        // file appears in the system Files/Documents picker under Download.
        val relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore refused to create $name")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: error("cannot open output stream for $name")
            val done = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
        } catch (throwable: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw throwable
        }
        return ExportResult(
            uri = uri,
            relativePath = "$relativePath/$name",
            name = name,
        )
    }

    private fun prune(dir: File) {
        runCatching {
            val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".log") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            files.drop(MAX_KEPT_SESSIONS).forEach { it.delete() }
        }
    }
}
