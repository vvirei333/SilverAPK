package dev.silver.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.VibratorManager
import android.graphics.Paint
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Toast
import android.os.Handler
import android.os.Looper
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private var notifyId = 4200
    private var channelReady = false
    private var audioTrack: AudioTrack? = null
    private var audioTotal = 0L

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
                processCommands()
                processAudio()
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

    private fun processCommands() {
        val buf = shared ?: return
        synchronized(lock) {
            val head = buf.getInt(CMD_OFF)
            var tail = buf.getInt(CMD_OFF + 4)
            while (tail != head) {
                val off = CMD_DATA + tail * CMD_SLOT_BYTES
                val op = buf.getInt(off)
                val len = buf.getInt(off + 4).coerceIn(0, 52)
                val bytes = ByteArray(len)
                val dup = buf.duplicate()
                dup.position(off + 8)
                dup.get(bytes, 0, len)
                val message = String(bytes, Charsets.UTF_8)
                tail = (tail + 1) % CMD_SLOTS
                buf.putInt(CMD_OFF + 4, tail)
                mainHandler.post { executeHostCommand(op, message) }
            }
        }
    }

    private fun ensureAudioTrack(): AudioTrack? {
        audioTrack?.let { return it }
        return runCatching {
            val minBuf = AudioTrack.getMinBufferSize(
                AUDIO_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4096) * 2
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(AUDIO_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            audioTrack = track
            track
        }.getOrNull()
    }

    private fun processAudio() {
        val buf = shared ?: return
        val write = buf.getInt(AUDIO_OFF)
        val read = buf.getInt(AUDIO_OFF + 4)
        var avail = write - read
        if (avail <= 0) return
        val track = ensureAudioTrack() ?: return
        var played = 0
        while (avail > 0) {
            val pos = (read + played) % AUDIO_CAP
            val chunk = minOf(avail, AUDIO_CAP - pos, 4096)
            val bytes = ByteArray(chunk)
            val dup = buf.duplicate()
            dup.position(AUDIO_DATA + pos)
            dup.get(bytes, 0, chunk)
            val n = track.write(bytes, 0, chunk, AudioTrack.WRITE_NON_BLOCKING)
            if (n <= 0) break
            played += n
            avail -= n
        }
        if (played > 0) {
            buf.putInt(AUDIO_OFF + 4, read + played)
            audioTotal += played
            runCatching {
                File(sfs, "host-ack.txt").appendText(
                    "${System.currentTimeMillis()} op=audio-pcm result=played bytes=$played total=$audioTotal\n",
                )
            }
        }
    }

    private fun executeHostCommand(op: Int, message: String) {
        val ctx = context.applicationContext
        var result = "unknown"
        runCatching {
            when (op) {
                OP_TOAST -> {
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                    result = "toast-shown"
                }
                OP_CLIPBOARD -> {
                    val cm = ctx.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("SilverAPK guest", message))
                    result = if (cm != null) "clipboard-set" else "clipboard-unavailable"
                }
                OP_NOTIFY -> {
                    val nm = ctx.getSystemService(NotificationManager::class.java)
                    if (nm != null) {
                        if (!channelReady) {
                            nm.createNotificationChannel(
                                NotificationChannel(
                                    CHANNEL_ID,
                                    "SilverAPK host bridge",
                                    NotificationManager.IMPORTANCE_DEFAULT,
                                ),
                            )
                            channelReady = true
                        }
                        val granted = ctx.checkSelfPermission(
                            "android.permission.POST_NOTIFICATIONS",
                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            val n = Notification.Builder(ctx, CHANNEL_ID)
                                .setSmallIcon(android.R.drawable.ic_dialog_info)
                                .setContentTitle("crDroid GSI host bridge")
                                .setContentText(message)
                                .setAutoCancel(true)
                                .build()
                            nm.notify(notifyId++, n)
                            result = "notification-posted"
                        } else {
                            result = "notification-denied"
                        }
                    }
                }
                OP_TONE -> {
                    val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
                    tone.startTone(ToneGenerator.TONE_DTMF_1, 400)
                    mainHandler.postDelayed({ runCatching { tone.release() } }, 600)
                    result = "tone-started"
                }
                OP_VIBRATE -> {
                    val vm = ctx.getSystemService(VibratorManager::class.java)
                    val vib = vm?.defaultVibrator
                    if (vib != null && vib.hasVibrator()) {
                        vib.vibrate(
                            VibrationEffect.createOneShot(
                                250,
                                VibrationEffect.DEFAULT_AMPLITUDE,
                            ),
                        )
                        result = "vibrated"
                    } else {
                        result = "vibrator-unavailable"
                    }
                }
                OP_INTENT -> {
                    val action = message.ifBlank { "android.settings.SETTINGS" }
                    val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                    result = "intent-started:$action"
                }
                else -> result = "unsupported-op-$op"
            }
        }.onFailure { result = "error:${it.javaClass.simpleName}:${it.message}" }
        runCatching {
            statusFile.parentFile?.mkdirs()
            File(sfs, "host-ack.txt").appendText(
                "${System.currentTimeMillis()} op=$op result=$result msg=$message\n",
            )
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
        const val CMD_OFF = 0x90000
        const val CMD_DATA = 0x90010
        const val CMD_SLOTS = 16
        const val CMD_SLOT_BYTES = 64
        const val OP_TOAST = 1
        const val OP_CLIPBOARD = 2
        const val OP_NOTIFY = 3
        const val OP_TONE = 4
        const val OP_VIBRATE = 5
        const val OP_INTENT = 6
        const val CHANNEL_ID = "silver_host_bridge"
        const val AUDIO_OFF = 0xA0000
        const val AUDIO_DATA = 0xA0010
        const val AUDIO_CAP = 32768
        const val AUDIO_RATE = 44100
    }
}
