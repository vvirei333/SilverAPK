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
import android.content.IntentFilter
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
    private var mappingSize = 0
    private var mirrorValid = false
    private var mirrorW = 0
    private var mirrorH = 0
    private var mirrorTileH = 0
    private var mirrorTileCount = 0
    private var mirrorStride = 0
    private var mirrorTileBitmaps: Array<Bitmap?> = emptyArray()
    private var mirrorTileSeq = IntArray(0)
    private var mirrorPixels = IntArray(0)
    private var mirrorLastFrameSeq = -1
    private var mirrorFrames = 0
    private var mirrorLastLog = 0L
    private var mirrorDirty = false
    private var guestDirty = false
    private var touchDirty = false
    private var hostStatusSeq = 0
    private var lastHostStatusMs = 0L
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
                if (raf.length() < MIRROR_FILE_SIZE.toLong()) raf.setLength(MIRROR_FILE_SIZE.toLong())
                val mapped = raf.channel
                    .map(FileChannel.MapMode.READ_WRITE, 0, MIRROR_FILE_SIZE.toLong())
                    .order(ByteOrder.LITTLE_ENDIAN)
                mappingSize = mapped.capacity()
                shared = mapped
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
        var lastStatusWrite = 0L
        while (running) {
            var canvas: Canvas? = null
            var drew = false
            try {
                val shouldDraw = synchronized(lock) {
                    refreshMirrorFrame()
                    refreshGuestFrame()
                    frame == 0L || mirrorDirty || guestDirty || touchDirty
                }
                if (shouldDraw) {
                    canvas = runCatching { holder.lockHardwareCanvas() }.getOrNull()
                        ?: holder.lockCanvas()
                    if (canvas != null) {
                        drawFrame(canvas)
                        frame++
                        drew = true
                    }
                    synchronized(lock) {
                        mirrorDirty = false
                        guestDirty = false
                        touchDirty = false
                    }
                }
                processCommands()
                processAudio()
            } catch (_: Throwable) {
            } finally {
                if (canvas != null) runCatching { holder.unlockCanvasAndPost(canvas) }
            }
            val now = System.currentTimeMillis()
            if (now - lastHostStatusMs >= 1000L) {
                lastHostStatusMs = now
                runCatching { writeHostStatus(now) }
            }
            if (now - lastStatusWrite >= 500L) {
                lastStatusWrite = now
                synchronized(lock) {
                    runCatching {
                        statusFile.writeText(
                            "state=running size=${width}x${height} frame=$frame " +
                                "dev=${if (shared != null) "mapped" else "missing"} " +
                                "guest=${guestW}x${guestH} seq=$lastSeq " +
                                "mirror=${if (mirrorValid) "${mirrorW}x${mirrorH} f=$mirrorLastFrameSeq" else "none"} " +
                                "mirrorFrames=$mirrorFrames\n",
                        )
                    }
                }
            }
            try {
                Thread.sleep(if (drew) 16L else 66L)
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

    private fun writeHostStatus(nowMs: Long) {
        val buf = shared ?: return
        val ctx = context.applicationContext
        var level = -1
        var status = 0
        var plugged = 0
        var temp = 0
        var voltage = 0
        runCatching {
            val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (b != null) {
                level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                status = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, 0)
                plugged = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)
                temp = b.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0)
                voltage = b.getIntExtra(android.os.BatteryManager.EXTRA_VOLTAGE, 0)
            }
        }
        var wifi = 0
        var mobile = 0
        var wifiLevel = 0
        var airplane = 0
        runCatching {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            if (caps != null) {
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) wifi = 1
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) mobile = 1
                val sig = caps.signalStrength
                if (wifi == 1) {
                    wifiLevel = when {
                        sig >= -55 -> 4
                        sig >= -65 -> 3
                        sig >= -75 -> 2
                        sig >= -85 -> 1
                        sig == 0 -> 3
                        else -> 0
                    }
                } else if (mobile == 1) {
                    wifiLevel = when {
                        sig >= -70 -> 4
                        sig >= -85 -> 3
                        sig >= -95 -> 2
                        sig >= -105 -> 1
                        else -> 0
                    }
                }
            }
            airplane = runCatching {
                android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.AIRPLANE_MODE_ON, 0)
            }.getOrDefault(0)
        }
        if (wifi == 1 && wifiLevel <= 0) wifiLevel = 3
        val am = ctx.getSystemService(android.media.AudioManager::class.java)
        val ringer = am?.ringerMode ?: -1
        val musicVol = am?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: 0
        val musicMax = am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 0
        val ringVol = am?.getStreamVolume(android.media.AudioManager.STREAM_RING) ?: 0
        val ringMax = am?.getStreamMaxVolume(android.media.AudioManager.STREAM_RING) ?: 0
        val tzId = java.util.TimeZone.getDefault().id
        val tzOff = java.util.TimeZone.getDefault().getOffset(nowMs) / 60000
        synchronized(lock) {
            hostStatusSeq += 2
            buf.putInt(HOST_STATUS_SEQ_OFF, hostStatusSeq - 1)
            buf.putLong(HOST_STATUS_EPOCH_OFF, nowMs)
            buf.putInt(HOST_STATUS_TZOFF_OFF, tzOff)
            buf.putInt(HOST_STATUS_BATT_LEVEL_OFF, level)
            buf.putInt(HOST_STATUS_BATT_STATUS_OFF, status)
            buf.putInt(HOST_STATUS_BATT_PLUGGED_OFF, plugged)
            buf.putInt(HOST_STATUS_BATT_TEMP_OFF, temp)
            buf.putInt(HOST_STATUS_BATT_VOLT_OFF, voltage)
            buf.putInt(HOST_STATUS_WIFI_OFF, wifi)
            buf.putInt(HOST_STATUS_WIFI_LEVEL_OFF, wifiLevel)
            buf.putInt(HOST_STATUS_MOBILE_OFF, mobile)
            buf.putInt(HOST_STATUS_AIRPLANE_OFF, airplane)
            buf.putInt(HOST_STATUS_RINGER_OFF, ringer)
            buf.putInt(HOST_STATUS_MUSIC_VOL_OFF, musicVol)
            buf.putInt(HOST_STATUS_MUSIC_MAX_OFF, musicMax)
            buf.putInt(HOST_STATUS_RING_VOL_OFF, ringVol)
            buf.putInt(HOST_STATUS_RING_MAX_OFF, ringMax)
            val tzBytes = tzId.toByteArray(Charsets.UTF_8)
            var i = 0
            while (i < 63) {
                buf.put(HOST_STATUS_TZNAME_OFF + i, if (i < tzBytes.size) tzBytes[i] else 0)
                i++
            }
            buf.putInt(HOST_STATUS_MAGIC_OFF, HOST_STATUS_MAGIC)
            buf.putInt(HOST_STATUS_VER_OFF, HOST_STATUS_VERSION)
            buf.putInt(HOST_STATUS_SEQ_OFF, hostStatusSeq)
        }
    }

    private fun refreshMirrorFrame() {
        val buf = shared ?: return
        if (mappingSize < MIRROR_TILEDATA_OFF) { mirrorValid = false; return }
        val magic = buf.getInt(MIRROR_MAGIC_OFF)
        if (magic != MIRROR_MAGIC) { mirrorValid = false; return }
        val version = buf.getInt(MIRROR_VER_OFF)
        val w = buf.getInt(MIRROR_W_OFF)
        val h = buf.getInt(MIRROR_H_OFF)
        val tileH = buf.getInt(MIRROR_TILEH_OFF)
        val tileCount = buf.getInt(MIRROR_TILECOUNT_OFF)
        if (version != MIRROR_VERSION || w <= 0 || h <= 0 || w > MIRROR_MAX_W || h > MIRROR_MAX_H ||
            tileH <= 0 || tileH > 256 || tileCount <= 0 || tileCount > MIRROR_MAX_TILES
        ) {
            mirrorValid = false
            return
        }
        val stride = w * tileH * 4
        if (stride <= 0 || MIRROR_TILEDATA_OFF + tileCount * stride > mappingSize) {
            mirrorValid = false
            return
        }
        if (mirrorTileBitmaps.size != tileCount || mirrorW != w || mirrorH != h ||
            mirrorTileH != tileH || mirrorStride != stride
        ) {
            mirrorW = w
            mirrorH = h
            mirrorTileH = tileH
            mirrorTileCount = tileCount
            mirrorStride = stride
            mirrorTileBitmaps = arrayOfNulls(tileCount)
            mirrorTileSeq = IntArray(tileCount)
            mirrorPixels = IntArray(w * tileH)
            mirrorLastFrameSeq = -1
            mirrorValid = true
        }
        var changed = false
        for (i in 0 until tileCount) {
            val seqOff = MIRROR_TILESEQ_OFF + i * 4
            val s1 = buf.getInt(seqOff)
            if ((s1 and 1) != 0 || s1 == mirrorTileSeq[i]) continue
            val y = i * tileH
            val rows = minOf(tileH, h - y)
            if (rows <= 0) continue
            val need = w * rows
            if (mirrorPixels.size < need) {
                val grown = IntArray(need)
                mirrorPixels.copyInto(grown)
                mirrorPixels = grown
            }
            val tb = buf.duplicate()
            tb.order(ByteOrder.LITTLE_ENDIAN)
            tb.position(MIRROR_TILEDATA_OFF + i * stride)
            tb.asIntBuffer().get(mirrorPixels, 0, need)
            val s2 = buf.getInt(seqOff)
            if (s1 != s2 || (s2 and 1) != 0) continue
            var tileBmp = mirrorTileBitmaps[i]
            if (tileBmp == null || tileBmp.width != w || tileBmp.height != rows) {
                tileBmp = Bitmap.createBitmap(w, rows, Bitmap.Config.ARGB_8888)
                mirrorTileBitmaps[i] = tileBmp
            }
            tileBmp.setPixels(mirrorPixels, 0, w, 0, 0, w, rows)
            mirrorTileSeq[i] = s2
            changed = true
        }
        val fs = buf.getInt(MIRROR_FRAMESEQ_OFF)
        if (fs != mirrorLastFrameSeq) {
            mirrorLastFrameSeq = fs
            mirrorFrames++
            mirrorDirty = true
        }
        if (changed) mirrorDirty = true
        mirrorValid = true
        if (changed) {
            val now = System.nanoTime()
            if (mirrorLastLog == 0L || now - mirrorLastLog >= 3_000_000_000L) {
                mirrorLastLog = now
            }
        }
    }

    private fun drawMirror(canvas: Canvas): Boolean {
        if (!mirrorValid || mirrorW <= 0 || mirrorH <= 0) return false
        val cw = canvas.width
        val ch = canvas.height
        canvas.drawColor(Color.BLACK)
        val scale = minOf(cw.toFloat() / mirrorW, ch.toFloat() / mirrorH)
        val dw = mirrorW * scale
        val dh = mirrorH * scale
        val left = (cw - dw) * 0.5f
        val top = (ch - dh) * 0.5f
        paint.isFilterBitmap = false
        for (i in 0 until mirrorTileCount) {
            val bmp = mirrorTileBitmaps.getOrNull(i) ?: continue
            val y = i * mirrorTileH
            val rows = minOf(mirrorTileH, mirrorH - y)
            if (rows <= 0) continue
            val dst = android.graphics.RectF(
                left, top + y * scale, left + dw, top + (y + rows) * scale,
            )
            canvas.drawBitmap(bmp, null, dst, paint)
        }
        return true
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
        guestDirty = true
    }

    private fun drawFrame(canvas: Canvas) {
        var haveMirror: Boolean
        synchronized(lock) {
            haveMirror = mirrorValid
        }
        val cw = canvas.width
        val ch = canvas.height
        if (haveMirror && drawMirror(canvas)) {
            // Mirror frame drawn from probe shm tiles.
        } else {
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
        }
        if (!haveMirror && lastTouchX >= 0f) {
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
            touchDirty = true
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
        const val MIRROR_MAGIC = 0x534D4952
        const val MIRROR_VERSION = 1
        const val MIRROR_MAGIC_OFF = 0x100000
        const val MIRROR_VER_OFF = 0x100004
        const val MIRROR_W_OFF = 0x100008
        const val MIRROR_H_OFF = 0x10000C
        const val MIRROR_TILEH_OFF = 0x100010
        const val MIRROR_TILECOUNT_OFF = 0x100014
        const val MIRROR_FRAMESEQ_OFF = 0x100018
        const val MIRROR_TIMESTAMP_OFF = 0x100020
        const val MIRROR_TILESEQ_OFF = 0x100040
        const val MIRROR_TILEDATA_OFF = 0x102000
        const val MIRROR_MAX_W = 1240
        const val MIRROR_MAX_H = 2772
        const val MIRROR_MAX_TILES = 44
        const val MIRROR_FILE_SIZE = 15024128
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
        const val HOST_STATUS_OFF = 0xC0000
        const val HOST_STATUS_MAGIC = 0x48535431
        const val HOST_STATUS_VERSION = 1
        const val HOST_STATUS_MAGIC_OFF = HOST_STATUS_OFF + 0x00
        const val HOST_STATUS_VER_OFF = HOST_STATUS_OFF + 0x04
        const val HOST_STATUS_SEQ_OFF = HOST_STATUS_OFF + 0x08
        const val HOST_STATUS_EPOCH_OFF = HOST_STATUS_OFF + 0x10
        const val HOST_STATUS_TZOFF_OFF = HOST_STATUS_OFF + 0x18
        const val HOST_STATUS_BATT_LEVEL_OFF = HOST_STATUS_OFF + 0x1C
        const val HOST_STATUS_BATT_STATUS_OFF = HOST_STATUS_OFF + 0x20
        const val HOST_STATUS_BATT_PLUGGED_OFF = HOST_STATUS_OFF + 0x24
        const val HOST_STATUS_BATT_TEMP_OFF = HOST_STATUS_OFF + 0x28
        const val HOST_STATUS_BATT_VOLT_OFF = HOST_STATUS_OFF + 0x2C
        const val HOST_STATUS_WIFI_OFF = HOST_STATUS_OFF + 0x30
        const val HOST_STATUS_WIFI_LEVEL_OFF = HOST_STATUS_OFF + 0x34
        const val HOST_STATUS_MOBILE_OFF = HOST_STATUS_OFF + 0x38
        const val HOST_STATUS_AIRPLANE_OFF = HOST_STATUS_OFF + 0x3C
        const val HOST_STATUS_RINGER_OFF = HOST_STATUS_OFF + 0x40
        const val HOST_STATUS_MUSIC_VOL_OFF = HOST_STATUS_OFF + 0x44
        const val HOST_STATUS_MUSIC_MAX_OFF = HOST_STATUS_OFF + 0x48
        const val HOST_STATUS_RING_VOL_OFF = HOST_STATUS_OFF + 0x4C
        const val HOST_STATUS_RING_MAX_OFF = HOST_STATUS_OFF + 0x50
        const val HOST_STATUS_TZNAME_OFF = HOST_STATUS_OFF + 0x80
    }
}
