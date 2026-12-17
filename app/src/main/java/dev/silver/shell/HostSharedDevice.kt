package dev.silver.shell

import android.content.Context
import android.view.KeyEvent
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Mapped host device helpers shared by the Activity and SurfaceView. */
object HostSharedDevice {
    const val DEVICE_SIZE = 0x100000
    const val KEY_OFF = 0xB0000
    const val KEY_DATA = 0xB0010
    const val KEY_SLOTS = 64
    const val KEY_EVENT_BYTES = 8

    @Volatile private var buffer: ByteBuffer? = null

    @Synchronized
    fun map(context: Context): ByteBuffer? {
        buffer?.let { return it }
        val root = File(context.filesDir, "root")
        val file = File(File(root, "dev").apply { mkdirs() }, "display")
        return runCatching {
            RandomAccessFile(file, "rw").use { raf ->
                if (raf.length() < DEVICE_SIZE.toLong()) raf.setLength(DEVICE_SIZE.toLong())
                raf.channel
                    .map(FileChannel.MapMode.READ_WRITE, 0, DEVICE_SIZE.toLong())
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .also { buffer = it }
            }
        }.getOrNull()
    }

    fun enqueueKey(context: Context, event: KeyEvent): Boolean {
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> 0
            KeyEvent.ACTION_UP -> 1
            else -> return false
        }
        val buf = map(context) ?: return false
        synchronized(this) {
            val head = buf.getInt(KEY_OFF)
            val tail = buf.getInt(KEY_OFF + 4)
            val next = (head + 1) % KEY_SLOTS
            if (next == tail) return false
            val off = KEY_DATA + head * KEY_EVENT_BYTES
            buf.putInt(off, event.keyCode)
            buf.putInt(off + 4, action)
            buf.putInt(KEY_OFF, next)
        }
        return true
    }
}
