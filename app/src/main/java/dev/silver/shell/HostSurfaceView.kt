package dev.silver.shell

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.File

/**
 * Android host Surface + touch bridge.
 *
 * Guest OS -> kernel -> APK frame path: the Silver guest writes a tiny text
 * framebuffer to `/sfs/fb.txt` (`W H` followed by `W*H` RRGGBB colors); this
 * SurfaceView maps it onto the Android Surface.  APK -> OS input path:
 * touches on the Surface are appended to `/sfs/input-events.txt`, which the
 * guest reads with its normal filesystem syscalls.
 */
class HostSurfaceView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
    private val sfs = File(File(context.filesDir, "root"), "sfs").apply { mkdirs() }
    private val fbFile = File(sfs, "fb.txt")
    private val eventsFile = File(sfs, "input-events.txt")
    private val statusFile = File(sfs, "host-surface.txt")
    private val paint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
    }
    private val lock = Any()
    @Volatile private var running = false
    private var renderThread: Thread? = null
    private var frame = 0L
    private var fbStamp = -1L
    private var fbLoaded = false
    private var fbW = 0
    private var fbH = 0
    private var fbPixels = IntArray(0)
    private var lastTouchX = -1f
    private var lastTouchY = -1f

    init {
        holder.addCallback(this)
        isClickable = true
        isFocusable = true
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
            statusFile.writeText("state=changed size=${width}x${height} frame=$frame fb=$fbLoaded\n")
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
                if (canvas != null) {
                    runCatching { holder.unlockCanvasAndPost(canvas) }
                }
            }
            synchronized(lock) {
                runCatching {
                    statusFile.writeText(
                        "state=running size=${width}x${height} frame=$frame fb=$fbLoaded" +
                            (if (fbLoaded) " fbSize=${fbW}x${fbH}" else "") + "\n",
                    )
                }
            }
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun refreshFramebuffer() {
        val stamp = if (fbFile.isFile) fbFile.lastModified() xor fbFile.length() else -1L
        if (stamp == fbStamp) return
        fbStamp = stamp
        fbLoaded = false
        fbPixels = IntArray(0)
        val text = runCatching { if (fbFile.length() <= 262144) fbFile.readText() else "" }.getOrDefault("")
        if (text.isBlank()) return
        val tokens = text.trim().split(Regex("\\s+"))
        if (tokens.size < 2) return
        val w = tokens[0].toIntOrNull() ?: return
        val h = tokens[1].toIntOrNull() ?: return
        if (w !in 1..64 || h !in 1..64 || tokens.size < 2 + w * h) return
        val pixels = IntArray(w * h)
        for (i in 0 until w * h) {
            val raw = tokens[2 + i].removePrefix("#").removePrefix("0x")
            if (raw.length != 6) return
            val rgb = raw.toIntOrNull(16) ?: return
            pixels[i] = Color.rgb((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
        }
        fbW = w
        fbH = h
        fbPixels = pixels
        fbLoaded = true
    }

    private fun drawFrame(canvas: Canvas) {
        synchronized(lock) { refreshFramebuffer() }
        val cw = canvas.width
        val ch = canvas.height
        canvas.drawColor(Color.rgb(10, 16, 22))
        if (fbLoaded && fbW > 0 && fbH > 0) {
            val scale = minOf(cw.toFloat() / fbW, ch.toFloat() / fbH)
            val dw = fbW * scale
            val dh = fbH * scale
            val ox = (cw - dw) / 2f
            val oy = (ch - dh) / 2f
            paint.style = Paint.Style.FILL
            for (y in 0 until fbH) {
                for (x in 0 until fbW) {
                    paint.color = fbPixels[y * fbW + x]
                    canvas.drawRect(
                        ox + x * scale,
                        oy + y * scale,
                        ox + (x + 1) * scale,
                        oy + (y + 1) * scale,
                        paint,
                    )
                }
            }
            canvas.drawText("guest fb ${fbW}x${fbH} frame=$frame", 16f, ch - 16f, textPaint)
        } else {
            // Host-side fallback pattern so the Surface and bridge are visibly alive.
            val bars = intArrayOf(
                Color.rgb(65, 208, 123), Color.rgb(65, 140, 220),
                Color.rgb(235, 190, 70), Color.rgb(220, 80, 90),
            )
            val barW = cw / bars.size
            for (i in bars.indices) {
                paint.color = bars[i]
                canvas.drawRect((i * barW).toFloat(), 0f, ((i + 1) * barW).toFloat(), ch.toFloat(), paint)
            }
            val sweep = ((frame * 40) % (cw + 80)).toFloat() - 40f
            paint.color = Color.WHITE
            canvas.drawRect(sweep, ch - 14f, sweep + 40f, ch.toFloat(), paint)
            canvas.drawText("SilverAPK host surface frame=$frame (waiting /sfs/fb.txt)", 18f, 42f, textPaint)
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
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> "down"
            MotionEvent.ACTION_MOVE -> "move"
            MotionEvent.ACTION_UP -> "up"
            MotionEvent.ACTION_CANCEL -> "cancel"
            else -> return true
        }
        lastTouchX = event.x
        lastTouchY = event.y
        synchronized(lock) {
            runCatching {
                eventsFile.appendText(
                    "${System.currentTimeMillis()} $action ${event.x.toInt()} ${event.y.toInt()} " +
                        "pressure=${"%.2f".format(event.pressure)} pointers=${event.pointerCount}\n",
                )
            }
        }
        return true
    }
}
