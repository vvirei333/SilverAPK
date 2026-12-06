package dev.silver.shell

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class FirmwareAsset(
    val file: String,
    val url: String,
    val sha256: String,
    val size: Long,
)

data class FirmwarePayload(
    val id: String,
    val kernel: FirmwareAsset,
    val disk: FirmwareAsset?,
)

data class FirmwareManifest(val version: String, val payloads: List<FirmwarePayload>) {
    fun payload(id: String): FirmwarePayload? = payloads.firstOrNull { it.id == id }
}

object FirmwareRepository {
    fun fetch(manifestUrl: String): FirmwareManifest {
        val connection = URL(manifestUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "SilverAPK")
        connection.instanceFollowRedirects = true
        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("HTTP ${connection.responseCode}")
            }
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(text)
            val array = root.getJSONArray("payloads")
            val payloads = buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val kernel = asset(item.getJSONObject("kernel"))
                    val disk = item.optJSONObject("disk")?.let { asset(it) }
                    add(FirmwarePayload(item.getString("id"), kernel, disk))
                }
            }
            return FirmwareManifest(root.optString("version", "?"), payloads)
        } finally {
            connection.disconnect()
        }
    }

    fun install(
        context: Context,
        manifestUrl: String,
        payloadId: String,
        onProgress: (Float, String) -> Unit,
    ): Pair<File, File?> {
        val manifest = fetch(manifestUrl)
        val payload = manifest.payload(payloadId)
            ?: throw IOException("payload '$payloadId' is not in the manifest")
        val directory = File(context.getExternalFilesDir(null), "firmware").apply { mkdirs() }
        val total = payload.kernel.size + (payload.disk?.size ?: 0L)
        var already = 0L
        val kernel = download(payload.kernel, directory) { done ->
            onProgress(((already + done).toFloat() / total).coerceIn(0f, 1f), payload.kernel.file)
        }
        already += payload.kernel.size
        val disk = payload.disk?.let { asset ->
            download(asset, directory) { done ->
                onProgress(((already + done).toFloat() / total).coerceIn(0f, 1f), asset.file)
            }
        }
        onProgress(1f, "ready")
        return kernel to disk
    }

    private fun asset(json: JSONObject) = FirmwareAsset(
        file = json.getString("file"),
        url = json.getString("url"),
        sha256 = json.getString("sha256").lowercase(),
        size = json.getLong("size"),
    )

    private fun download(asset: FirmwareAsset, directory: File, onProgress: (Long) -> Unit): File {
        val target = File(directory, asset.file)
        if (target.isFile && target.length() == asset.size && digest(target) == asset.sha256) {
            onProgress(asset.size)
            return target
        }
        val part = File(directory, "${asset.file}.part")
        val connection = URL(asset.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("User-Agent", "SilverAPK")
        connection.instanceFollowRedirects = true
        try {
            if (connection.responseCode !in 200..299) {
                throw IOException("HTTP ${connection.responseCode} for ${asset.file}")
            }
            val declared = connection.contentLengthLong
            val expected = if (declared > 0) declared else asset.size
            var done = 0L
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        onProgress(done.coerceAtMost(expected))
                    }
                }
            }
            if (part.length() != asset.size || digest(part) != asset.sha256) {
                throw IOException("checksum mismatch for ${asset.file}")
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("cannot install ${asset.file}")
            return target
        } finally {
            connection.disconnect()
            if (part.exists()) part.delete()
        }
    }

    private fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
