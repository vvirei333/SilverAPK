package dev.silver.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Android host shared-memory display + input device.
 *
 * The device is `filesDir/root/dev/display` (1 MiB, MAP_SHARED): the APK's
 * SurfaceView maps it here, and `libskernel.so` maps the same pages into the
 * guest at 0x70000000 via Silver syscall 130. Layout:
 *   0x00000 u32 width, u32 height, u32 frameSeq, u32 flags
 *   0x00100 RGBX/ARGB8888 pixels (little-endian 0xFFRRGGBB), max 256 KiB
 *   0x80000 u32 inputHead, u32 inputTail
 *   0x80010 256 events x 16 bytes: u32 type(0/1/2), x, y, pressure
 * Guest -> APK frames are written straight into the mapped pixels; APK ->
 * guest touch events are queued in the mapped ring (no /sfs polling).
 */
class HostSurfaceView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
    private val root = File(context.filesDir, "root")
    private val sfs = File(root, "sfs").apply { mkdirs() }
    private val deviceFile = File(File(root, "dev").apply { mkdirs() }, "display")
    private val statusFile = File(sfs, "host-surface.txt")
    private val paint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
    }
    private val lock = Any()
    private var shared: ByteBuffer? = null
    @Volatile private var running = false
    private var renderThread: Thread? = null
    private var frame = 0L
    private var lastSeq = -1
    private var guestW = 0
    private var guestH = 0
    private var guestPixels = IntArray(0)
    private var bitmap: Bitmap? = null
    private var lastTouchX = -1f
    private var lastTouchY = -1f

    init {
        holder.addCallback(this)
        isClickable = true
        isFocusable = true
        runCatching {
            RandomAccessFile(deviceFile, "rw").use { raf ->
                if (raf.length() < DEVICE_SIZE.toLong()) raf.setLength(DEVICE_SIZE.toLong())
                shared = raf.channel
                    .map(FileChannel.MapMode.READ_WRITE, 0, DEVICE_SIZE.toLong())
                    .order(ByteOrder.LITTLE_ENDIAN)
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        renderThread = Thread({ renderLoop(holder) }, "silver-host-surface").also {
            it.isDaemon = true
            it.start()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(lock) {
            runCatching { statusFile.writeText("state=changed size=${width}x${height}\n") }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        runCatching { renderThread?.join(500) }
        renderThread = null
    }

    private fun renderLoop(holder: SurfaceHolder) {
        while (running) {
            var canvas: Canvas? = null
            try {
                canvas = holder.lockCanvas()
                if (canvas != null) {
                    drawFrame(canvas)
                    frame++
                }
            } catch (_: Throwable) {
            } finally {
                if (canvas != null) runCatching { holder.unlockCanvasAndPost(canvas) }
            }
            synchronized(lock) {
                runCatching {
                    statusFile.writeText(
                        "state=running size=${width}x${height} frame=$frame " +
                            "dev=${if (shared != null) "mapped" else "missing"} " +
                            "guest=${guestW}x${guestH} seq=$lastSeq\n",
                    )
                }
            }
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun refreshGuestFrame() {
        val buf = shared ?: return
        val w = buf.getInt(0)
        val h = buf.getInt(4)
        val seq = buf.getInt(8)
        if (seq == lastSeq || w !in 1..512 || h !in 1..512 || w * h * 4 > PIXEL_BYTES) return
        if (w != guestW || h != guestH || bitmap == null) {
            guestW = w
            guestH = h
            guestPixels = IntArray(w * h)
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        val slice = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        slice.position(PIXELS_OFF)
        slice.asIntBuffer().get(guestPixels, 0, w * h)
        bitmap?.setPixels(guestPixels, 0, w, 0, 0, w, h)
        lastSeq = seq
    }

    private fun drawFrame(canvas: Canvas) {
        synchronized(lock) { refreshGuestFrame() }
        val cw = canvas.width
        val ch = canvas.height
        canvas.drawColor(Color.rgb(10, 16, 22))
        val bmp = bitmap
        if (bmp != null && lastSeq > 0) {
            val scale = minOf(cw.toFloat() / bmp.width, ch.toFloat() / bmp.height)
            val dw = (bmp.width * scale).toInt()
            val dh = (bmp.height * scale).toInt()
            val left = (cw - dw) / 2
            val top = (ch - dh) / 2
            paint.isFilterBitmap = false
            canvas.drawBitmap(bmp, null, android.graphics.Rect(left, top, left + dw, top + dh), paint)
            canvas.drawText("guest dev ${bmp.width}x${bmp.height} seq=$lastSeq", 16f, ch - 16f, textPaint)
        } else {
            val bars = intArrayOf(
                Color.rgb(65, 208, 123), Color.rgb(65, 140, 220),
                Color.rgb(235, 190, 70), Color.rgb(220, 80, 90),
            )
            val barW = cw / bars.size
            for (i in bars.indices) {
                paint.color = bars[i]
                canvas.drawRect((i * barW).toFloat(), 0f, ((i + 1) * barW).toFloat(), ch.toFloat(), paint)
            }
            canvas.drawText("SilverAPK display device frame=$frame (guest seq 0)", 18f, 42f, textPaint)
        }
        if (lastTouchX >= 0f) {
            paint.color = Color.WHITE
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 4f
            canvas.drawCircle(lastTouchX, lastTouchY, 22f, paint)
            canvas.drawLine(lastTouchX - 30f, lastTouchY, lastTouchX + 30f, lastTouchY, paint)
            canvas.drawLine(lastTouchX, lastTouchY - 30f, lastTouchX, lastTouchY + 30f, paint)
            paint.style = Paint.Style.FILL
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val type = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> 0
            MotionEvent.ACTION_MOVE -> 1
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 2
            else -> return true
        }
        lastTouchX = event.x
        lastTouchY = event.y
        synchronized(lock) {
            val buf = shared ?: return true
            runCatching {
                val head = buf.getInt(INPUT_OFF)
                val tail = buf.getInt(INPUT_OFF + 4)
                val next = (head + 1) % INPUT_EVENTS
                if (next != tail) {
                    val off = INPUT_DATA + head * INPUT_EVENT_SIZE
                    buf.putInt(off, type)
                    buf.putInt(off + 4, event.x.toInt())
                    buf.putInt(off + 8, event.y.toInt())
                    buf.putInt(off + 12, (event.pressure * 65535f).toInt().coerceIn(0, 65535))
                    buf.putInt(INPUT_OFF, next)
                }
            }
        }
        return true
    }

    companion object {
        const val DEVICE_SIZE = 0x100000
        const val PIXELS_OFF = 0x100
        const val PIXEL_BYTES = 0x7FF00
        const val INPUT_OFF = 0x80000
        const val INPUT_DATA = 0x80010
        const val INPUT_EVENTS = 256
        const val INPUT_EVENT_SIZE = 16
    }
}
