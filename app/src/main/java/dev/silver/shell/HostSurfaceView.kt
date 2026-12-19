package dev.silver.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.WallpaperManager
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
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.widget.FrameLayout
import android.widget.Toast
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
class HostSurfaceView(context: Context) : FrameLayout(context), SurfaceHolder.Callback {
    // Bottom layer: black background + "hole" for the guest window tree (GPU-direct) / CPU mirror fallback.
    private val guestSurfaceView = SurfaceView(context)
    // Top layer (on top of the window): translucent overlay for toolbar / perf / loading / lock. Touch target.
    private val overlaySurfaceView = SurfaceView(context)
    private val holder: SurfaceHolder get() = overlaySurfaceView.holder
    @Volatile private var gpuDirect = false
    private val root = File(context.filesDir, "root")
    private val sfs = File(root, "sfs").apply { mkdirs() }
    private val gpuActiveFile = File(sfs, "gpu-active")
    private val gpuRectFile = File(sfs, "gpu-rect")
    @Volatile private var gpuActive = false
    private var gpuActiveCheckNs = 0L
    private val guestFpsFile = File(sfs, "guest-fps")
    private var guestFpsText = ""
    private var guestFpsReadNs = 0L
    private val deviceFile = File(File(root, "dev").apply { mkdirs() }, "display")
    private val statusFile = File(sfs, "host-surface.txt")
    private val paint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
    }
    private val lock = Any()
    var onFullToggle: (() -> Unit)? = null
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
    private var perfFps = 0f
    private var perfFrameMs = 0f
    private var perfMemMb = 0
    private var perfWindowStartNs = 0L
    private var perfWindowFrames = 0
    private var perfLastUpdateNs = 0L
    private var perfPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(130, 255, 170)
        textSize = 24f
        typeface = Typeface.MONOSPACE
        setShadowLayer(2f, 0f, 0f, Color.BLACK)
    }
    private var perfBgPaint = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private var guestReadyFile = File(sfs, "guest-ready")
    @Volatile private var guestReady = false
    @Volatile private var guestHalted = false
    private var loaderDoneNs = 0L
    private var bootStartMs = SystemClock.elapsedRealtime()
    @Volatile private var locked = false
    @Volatile private var activeButton: String? = null
    @Volatile private var buttonRects: List<Pair<String, RectF>> = emptyList()
    @Volatile private var toggleRect: RectF? = null
    @Volatile private var toolbarCollapsed = false
    @Volatile private var shuttingDown = false
    private var shutdownStartNs = 0L
    private var hostFullscreen = false
    private var lastActionLogFile = File(sfs, "host-actions.txt")
    private val toolbarBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(165, 12, 18, 28) }
    private val toolbarStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(150, 130, 200, 255)
    }
    private val toolbarTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val loaderTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 64f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val loaderSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(160, 190, 220)
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }
    private val loaderBarBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(34, 44, 60) }
    private val loaderBarFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(90, 170, 255) }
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

    private data class GsiApp(val id: String, val label: String, val bg: Int, val fg: Int = Color.WHITE)
    private data class DesktopHit(val app: GsiApp, val left: Float, val top: Float, val right: Float, val bottom: Float)

    private val gsiApps: List<GsiApp> = listOf(
        GsiApp("phone", "Phone", 0xFF34A853.toInt()),
        GsiApp("messages", "Messages", 0xFF1A73E8.toInt()),
        GsiApp("contacts", "Contacts", 0xFF4285F4.toInt()),
        GsiApp("camera", "Camera", 0xFF3C4043.toInt()),
        GsiApp("gallery", "Gallery", 0xFFEA4335.toInt()),
        GsiApp("clock", "Clock", 0xFF1F2937.toInt()),
        GsiApp("calculator", "Calculator", 0xFF1A73E8.toInt()),
        GsiApp("calendar", "Calendar", 0xFFF5F5F5.toInt(), 0xFF1A73E8.toInt()),
        GsiApp("settings", "Settings", 0xFF5F6368.toInt()),
        GsiApp("files", "Files", 0xFF4285F4.toInt()),
        GsiApp("music", "Music", 0xFFEA4335.toInt()),
        GsiApp("browser", "Browser", 0xFF1A73E8.toInt()),
        GsiApp("recorder", "Recorder", 0xFFEA4335.toInt()),
        GsiApp("email", "Email", 0xFF4285F4.toInt()),
        GsiApp("weather", "Weather", 0xFF00ACC1.toInt()),
        GsiApp("maps", "Maps", 0xFF34A853.toInt()),
        GsiApp("notes", "Notes", 0xFFF9AB00.toInt(), 0xFF202124.toInt()),
        GsiApp("radio", "FM Radio", 0xFF8E24AA.toInt()),
        GsiApp("downloads", "Downloads", 0xFF00ACC1.toInt()),
        GsiApp("themes", "Themes", 0xFF7B1FA2.toInt()),
    )
    private val gsiDockIds = listOf("phone", "messages", "browser", "camera")
    private val gsiDock: List<GsiApp> by lazy { gsiDockIds.mapNotNull { id -> gsiApps.firstOrNull { it.id == id } } }
    private val gsiGrid: List<GsiApp> by lazy { gsiApps.filter { it.id !in gsiDockIds } }

    private val customDesktopEnabled = false
    @Volatile private var openGsiApp: GsiApp? = null
    @Volatile private var desktopActive = false
    private var desktopDirty = false
    private var desktopAppsLoaded = false
    private var wallpaperDrawable: Drawable? = null
    private var gsiWallpaper: Bitmap? = null
    private var gsiWallpaperLoaded = false
    @Volatile private var desktopHits: List<DesktopHit> = emptyList()
    private var desktopLastMinute = -1L
    private var desktopPressActive = false
    private var desktopDownHit: DesktopHit? = null
    private var desktopDownX = 0f
    private var desktopDownY = 0f
    private var gsiPressActive = false
    private var gsiDownMirrorX = 0f
    private var gsiDownMirrorY = 0f
    private var desktopPage = 0
    private var desktopSwipeOffset = 0f
    private var desktopSwipeTracking = false
    private var desktopSwipeHorizontal = false
    private var desktopSwipeMoved = false
    private var desktopSwipeFromIcon = false
    private var desktopSwipeStartX = 0f
    private var desktopSwipeStartY = 0f
    private var desktopSwipeLastX = 0f
    private var pendingForward = false
    private var pendingForwarded = false
    private var pendingDownX = 0f
    private var pendingDownY = 0f
    private var pendingDownPressure = 0f
    private var gsiStatusForwarding = false
    @Volatile private var hostBatteryLevel = 84
    @Volatile private var hostWifi = 0
    @Volatile private var hostMobile = 0
    private val desktopPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val desktopTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 32f
    }

    init {
        guestSurfaceView.holder.setFormat(PixelFormat.RGBX_8888)
        overlaySurfaceView.setZOrderOnTop(true)
        overlaySurfaceView.holder.setFormat(PixelFormat.TRANSLUCENT)
        overlaySurfaceView.holder.addCallback(this)
        addView(guestSurfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // GPU-direct: the guest layer tree (z=-1) sits above this opaque base surface, so the
        // GSI wallpaper is blitted here once (GPU keeps it as a buffer; no per-frame CPU work).
        guestSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { baseWallpaperDirty = true }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) { baseWallpaperDirty = true }
            override fun surfaceDestroyed(h: SurfaceHolder) {}
        })
        addView(overlaySurfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        gpuDirect = !File(sfs, "gpu-off").exists()
        GpuBridge.enabled = gpuDirect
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

    @Volatile private var baseWallpaperDrawn = false
    @Volatile private var baseWallpaperDirty = true

    // Blit the wallpaper onto the base surface under the guest container layer (once per size change).
    private fun ensureBaseWallpaper() {
        if (!gpuDirect || !baseWallpaperDirty) return
        baseWallpaperDirty = false
        runCatching {
            val h = guestSurfaceView.holder
            if (h.surface?.isValid != true || h.surfaceFrame.width() <= 0) { baseWallpaperDirty = true; return }
            val c = h.lockCanvas()
            try { c.drawColor(Color.BLACK); drawGsiWallpaper(c) } finally { h.unlockCanvasAndPost(c) }
            baseWallpaperDrawn = true
        }.onFailure { baseWallpaperDirty = true }
    }

    private fun activateGpu() {
        if (!gpuDirect) return
        GpuBridge.activate(this)
        baseWallpaperDirty = true
        post { if (gpuDirect && GpuBridge.isActive(this)) writeGpuRect() }
    }

    private fun deactivateGpu() {
        if (gpuDirect) GpuBridge.deactivate(this)
    }

    private fun writeGpuRect() {
        if (!gpuDirect || guestSurfaceView.width <= 0) return
        runCatching {
            val loc = IntArray(2)
            guestSurfaceView.getLocationInWindow(loc)
            val txt = "${loc[0]} ${loc[1]} ${guestSurfaceView.width} ${guestSurfaceView.height}\n"
            if (gpuRectFile.takeIf { it.exists() }?.readText() != txt) gpuRectFile.writeText(txt)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!gpuDirect) return
        if (visibility == android.view.View.VISIBLE && isAttachedToWindow) activateGpu()
        else if (visibility != android.view.View.VISIBLE) deactivateGpu()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (windowVisibility == android.view.View.VISIBLE || isShown) activateGpu()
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

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Only the currently visible host view may drive the guest rect (control PiP vs guest window).
        if (!gpuDirect || !GpuBridge.isActive(this)) return
        writeGpuRect()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        deactivateGpu()
        running = false
        gpuActive = false
        runCatching { renderThread?.join(500) }
        renderThread = null
    }

    private fun renderLoop(holder: SurfaceHolder) {
        var lastStatusWrite = 0L
        var lastDrawNs = 0L
        var hwCanvas = false
        while (running) {
            var canvas: Canvas? = null
            var drew = false
            var wanted = false
            try {
                val shouldDraw = synchronized(lock) {
                    refreshMirrorFrame()
                    refreshGuestFrame()
                    if (desktopActive) {
                        val nowMs = System.currentTimeMillis()
                        val minute = nowMs / 60000L
                        if (minute != desktopLastMinute) {
                            desktopLastMinute = minute
                            desktopDirty = true
                        }
                        val open = openGsiApp
                        if (open != null && open.id == "clock") {
                            val sec = nowMs / 1000L
                            if (sec != desktopLastMinute) {
                                desktopLastMinute = sec
                                desktopDirty = true
                            }
                        }
                    }
                    frame == 0L || mirrorDirty || guestDirty || touchDirty || desktopDirty || shuttingDown ||
                    (gpuDirect && System.nanoTime() - lastDrawNs >= 400_000_000L) ||
                        (!guestReady && !guestHalted) ||
                        (guestReady && loaderDoneNs != 0L && System.nanoTime() - loaderDoneNs < 400_000_000L)
                }
                wanted = shouldDraw
                val nowNs = System.nanoTime()
                if (shouldDraw && (lastDrawNs == 0L || nowNs - lastDrawNs >= 8_000_000L)) {
                    synchronized(lock) {
                        mirrorDirty = false
                        guestDirty = false
                        touchDirty = false
                        desktopDirty = false
                    }
                    val hw = runCatching { holder.lockHardwareCanvas() }.getOrNull()
                    canvas = hw ?: holder.lockCanvas()
                    hwCanvas = hw != null
                    if (canvas != null) {
                        val nowNs = System.nanoTime()
                        val readyOnDisk = guestReadyFile.exists()
                        if (!guestHalted && readyOnDisk && !guestReady) {
                            guestReady = true
                            loaderDoneNs = nowNs
                        } else if (guestHalted && guestReady) {
                            guestReady = false
                        }
                        val fading = guestReady && loaderDoneNs != 0L && nowNs - loaderDoneNs < 400_000_000L
                        if (shuttingDown) {
                            if (guestReady && !guestHalted) drawFrame(canvas) else drawLoadingScreen(canvas)
                            val t = ((nowNs - shutdownStartNs) / 650_000_000.0).coerceIn(0.0, 1.0)
                            canvas.drawColor(Color.argb((255 * t).toInt().coerceIn(0, 255), 0, 0, 0))
                            if (t >= 1.0) {
                                shuttingDown = false
                                NativeRuntime.stopAosp()
                                runCatching { guestReadyFile.delete() }
                                guestReady = false
                                guestHalted = true
                                bootStartMs = SystemClock.elapsedRealtime()
                                synchronized(lock) { mirrorDirty = true }
                            }
                        } else if (locked) {
                            drawLockedScreen(canvas)
                        } else if (!guestReady || fading) {
                            if (guestReady) drawFrame(canvas)
                            val alpha = if (!guestReady) 255 else (255 - ((nowNs - loaderDoneNs) * 255L / 400_000_000L)).toInt().coerceIn(0, 255)
                            val sc = canvas.saveLayerAlpha(0f, 0f, canvas.width.toFloat(), canvas.height.toFloat(), alpha)
                            drawLoadingScreen(canvas)
                            canvas.restoreToCount(sc)
                        } else if (locked) {
                            drawLockedScreen(canvas)
                        } else if (gpuDirect && gpuActive) {
                            ensureBaseWallpaper()
                            // Guest layer tree is below the overlay: keep the overlay fully transparent.
                            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.SRC)
                        } else {
                            drawFrame(canvas)
                        }
                        drawToolbar(canvas)
                        drawPerfOverlay(canvas)
                        if (guestReady && loaderDoneNs != 0L && nowNs - loaderDoneNs >= 400_000_000L) {
                            loaderDoneNs = 0L
                            synchronized(lock) { mirrorDirty = true }
                        }
                        frame++
                        drew = true
                        lastDrawNs = System.nanoTime()
                    }
                }
                if (gpuDirect) {
                    val nn = System.nanoTime()
                    if (nn - gpuActiveCheckNs >= 200_000_000L) {
                        gpuActiveCheckNs = nn
                        gpuActive = gpuActiveFile.exists()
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
                                "dev=${if (shared != null) "mapped" else "missing"} gpu=${if (gpuActive) 1 else 0} " +
                                "guest=${guestW}x${guestH} seq=$lastSeq " +
                                "mirror=${if (mirrorValid) "${mirrorW}x${mirrorH} f=$mirrorLastFrameSeq" else "none"} " +
                                "mirrorFrames=$mirrorFrames desktop=${if (desktopActive) 1 else 0} hw=${if (hwCanvas) 1 else 0} wp=${gsiWallpaper?.width ?: 0}x${gsiWallpaper?.height ?: 0} perf=${String.format(Locale.US, "%.1ffps_%.1fms_%dMB", perfFps, perfFrameMs, perfMemMb)}\n",
                        )
                    }
                }
            }
            try {
                Thread.sleep(if (drew || wanted) 2L else 5L)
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

    // System/secure/global settings the guest should mirror from the host (read-only for the guest).
    private var lastHostSettings = ""
    private var lastHostSettingsWrite = 0L
    private fun writeHostSettings(nowMs: Long) {
        if (nowMs - lastHostSettingsWrite < 3000L) return
        lastHostSettingsWrite = nowMs
        runCatching {
            val ctx = context.applicationContext
            val cr = ctx.contentResolver
            fun g(tb: String, k: String): String = (Class.forName("android.provider.Settings\$$tb") as Class<*>)
                .getMethod("getString", android.content.ContentResolver::class.java, String::class.java)
                .invoke(null, cr, k)?.toString() ?: ""
            val sb = StringBuilder()
            for ((tb, keys) in listOf(
                "System" to listOf("screen_brightness", "screen_brightness_mode", "screen_off_timeout", "font_scale", "accelerometer_rotation", "locale", "time_12_24", "volume_music", "volume_ring", "volume_alarm", "haptic_feedback_enabled", "sound_effects_enabled"),
                "Secure" to listOf("ui_night_mode", "default_input_method", "long_press_timeout", "accessibility_reduce_motion" ),
                "Global" to listOf("wifi_on", "bluetooth_on", "airplane_mode_on", "zen_mode", "auto_time", "auto_time_zone", "mobile_data", "low_power"),
            )) {
                for (k in keys) { val v = g(tb, k); if (v.isNotEmpty()) sb.append(tb.lowercase()).append(';').append(k).append('=').append(v.replace('\n', ' ')).append('\n') }
            }
            sb.append("config;fontScale=").append(ctx.resources.configuration.fontScale).append('\n')
            val night = (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
            sb.append("config;night=").append(if (night) 1 else 0).append('\n')
            val txt = sb.toString()
            if (txt != lastHostSettings) {
                lastHostSettings = txt
                val tmp = File(sfs, "host-settings.txt.tmp")
                tmp.writeText(txt)
                tmp.renameTo(File(sfs, "host-settings.txt"))
            }
        }
    }

    private fun writeHostStatus(nowMs: Long) {
        val buf = shared ?: return
        writeHostSettings(nowMs)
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
        hostBatteryLevel = if (level in 0..100) level else hostBatteryLevel
        hostWifi = wifi
        hostMobile = mobile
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
            var tileBmp = mirrorTileBitmaps[i]
            if (tileBmp == null || tileBmp.width != w || tileBmp.height != rows) {
                tileBmp = Bitmap.createBitmap(w, rows, Bitmap.Config.ARGB_8888)
                mirrorTileBitmaps[i] = tileBmp
            }
            // Probe writes the raw RGBA_8888 bytes produced by Bitmap.copyPixelsToBuffer,
            // so copy them straight into the tile bitmap (no per-pixel Kotlin R/B swap).
            val tb = buf.duplicate()
            tb.order(ByteOrder.LITTLE_ENDIAN)
            val start = MIRROR_TILEDATA_OFF + i * stride
            tb.position(start)
            tb.limit(start + w * rows * 4)
            try {
                tileBmp.copyPixelsFromBuffer(tb)
            } catch (_: Throwable) {
                continue
            }
            val s2 = buf.getInt(seqOff)
            if (s1 != s2 || (s2 and 1) != 0) continue
            mirrorTileSeq[i] = s2
            changed = true
        }
        val fs = buf.getInt(MIRROR_FRAMESEQ_OFF)
        if (fs != mirrorLastFrameSeq) {
            mirrorLastFrameSeq = fs
            mirrorFrames++
            mirrorDirty = true
        }
        updatePerfStats()
        val desk = buf.getInt(MIRROR_DESKTOP_OFF) == 1
        if (desk != desktopActive) {
            desktopActive = desk
            desktopDirty = true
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

    private fun readProcRssMb(pid: Int): Int {
        return runCatching {
            val f = if (pid <= 0) File("/proc/self/status") else File("/proc/$pid/status")
            f.readLines().firstOrNull { it.startsWith("VmRSS:") }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.let { (it / 1024L).toInt() } ?: 0
        }.getOrNull() ?: 0
    }

    private fun updatePerfStats() {
        val now = System.nanoTime()
        if (gpuDirect && gpuActive && now - guestFpsReadNs >= 500_000_000L) {
            guestFpsReadNs = now
            guestFpsText = runCatching { guestFpsFile.readText().trim() }.getOrDefault("")
            val df = Regex("draws=(-?\\d+)").find(guestFpsText)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
            val vf = Regex("vsyncFps=(\\d+)").find(guestFpsText)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
            // Drawn frames are the real load; on a static screen nothing is drawn, so show the vsync rate the
            // guest compositor runs at instead of a misleading 0.
            perfFps = if (df > 0.5f) df else vf
            perfFrameMs = if (vf > 0.5f) 1000f / vf else 0f
        }
        if (perfWindowStartNs == 0L) {
            perfWindowStartNs = now
            perfWindowFrames = mirrorFrames
            perfLastUpdateNs = now
            return
        }
        if (now - perfLastUpdateNs < 500_000_000L) return
        val elapsed = (now - perfWindowStartNs).coerceAtLeast(1L)
        val frames = mirrorFrames - perfWindowFrames
        if (!(gpuDirect && gpuActive)) {
            perfFps = frames * 1_000_000_000f / elapsed.toFloat()
            perfFrameMs = if (perfFps > 0.05f) 1000f / perfFps else 0f
        }
        var mem = readProcRssMb(0)
        val probePid = runCatching { File(sfs, "probe.pid").readText().trim().toIntOrNull() }.getOrNull() ?: 0
        if (probePid > 0) mem += readProcRssMb(probePid)
        perfMemMb = mem
        perfWindowStartNs = now
        perfWindowFrames = mirrorFrames
        perfLastUpdateNs = now
    }

    private fun drawPerfOverlay(canvas: Canvas) {
        val txt = String.format(Locale.US, "%4.1ffps %4.1fms %4dMB", perfFps, perfFrameMs, perfMemMb)
        val tw = perfPaint.measureText(txt)
        val x = canvas.width - tw - 18f
        val y = 122f
        canvas.drawRect(x - 10f, y - 27f, x + tw + 10f, y + 9f, perfBgPaint)
        canvas.drawText(txt, x, y, perfPaint)
    }

    private fun enqueueNav(type: Int) {
        synchronized(lock) {
            val buf = shared ?: return
            runCatching {
                val head = buf.getInt(INPUT_OFF)
                val tail = buf.getInt(INPUT_OFF + 4)
                val next = (head + 1) % INPUT_EVENTS
                if (next != tail) {
                    val off = INPUT_DATA + head * INPUT_EVENT_SIZE
                    buf.putInt(off, type)
                    buf.putInt(off + 4, 0)
                    buf.putInt(off + 8, 0)
                    buf.putInt(off + 12, 0)
                    buf.putInt(INPUT_OFF, next)
                }
            }
        }
    }

    private fun logHostAction(action: String) {
        runCatching {
            val line = java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(java.util.Date()) + " action=" + action + " ready=" + guestReady + " halted=" + guestHalted + " locked=" + locked + " collapsed=" + toolbarCollapsed + "\n"
            lastActionLogFile.appendText(line)
        }
    }

    private fun performToolbarAction(id: String) {
        logHostAction(id)
        when (id) {
            "__TOGGLE" -> {
                toolbarCollapsed = !toolbarCollapsed
                synchronized(lock) { mirrorDirty = true }
                return
            }
            "BACK", "HOME", "REC" -> {
                if (!guestReady || guestHalted) {
                    runCatching { Toast.makeText(context, "System is booting...", Toast.LENGTH_SHORT).show() }
                    return
                }
                enqueueNav(when (id) { "BACK" -> 10; "HOME" -> 11; else -> 12 })
            }
            "FULL" -> {
                val cb = onFullToggle
                if (cb != null) {
                    cb()
                } else {
                    hostFullscreen = !hostFullscreen
                    val act = context as? Activity
                    val w = act?.window
                    if (w != null) {
                        try {
                            if (android.os.Build.VERSION.SDK_INT >= 30) {
                                val ic = w.insetsController
                                if (hostFullscreen) ic?.hide(android.view.WindowInsets.Type.systemBars())
                                else ic?.show(android.view.WindowInsets.Type.systemBars())
                            } else {
                                @Suppress("DEPRECATION")
                                w.decorView.systemUiVisibility = if (hostFullscreen)
                                    android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                                        android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                                        android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                                else 0
                            }
                        } catch (_: Throwable) {}
                    }
                    runCatching { Toast.makeText(context, "Fullscreen ${if (hostFullscreen) "ON" else "OFF"}", Toast.LENGTH_SHORT).show() }
                }
            }
            "VOL" -> {
                if (!guestReady || guestHalted) {
                    runCatching { Toast.makeText(context, "System is booting...", Toast.LENGTH_SHORT).show() }
                    return
                }
                enqueueNav(13)
            }
            "LOCK" -> {
                locked = !locked
                synchronized(lock) { mirrorDirty = true }
                runCatching { Toast.makeText(context, if (locked) "Locked" else "Wake", Toast.LENGTH_SHORT).show() }
            }
            "OFF" -> {
                if (shuttingDown) return
                // Do not allow shutdown while the guest OS is still booting the first time.
                if (!guestReady && !guestHalted) {
                    runCatching { Toast.makeText(context, "System is booting — shutdown locked", Toast.LENGTH_SHORT).show() }
                    return
                }
                if (NativeRuntime.aospRunning.value) {
                    // Smooth fade to black, then stop the guest OS.
                    shuttingDown = true
                    shutdownStartNs = System.nanoTime()
                    synchronized(lock) { mirrorDirty = true }
                    runCatching { Toast.makeText(context, "Shutting down...", Toast.LENGTH_SHORT).show() }
                } else {
                    guestHalted = false
                    bootStartMs = SystemClock.elapsedRealtime()
                    runCatching { guestReadyFile.delete() }
                    NativeRuntime.startAosp(context)
                }
                synchronized(lock) { mirrorDirty = true }
            }
        }
    }

    private fun drawToolbar(canvas: Canvas) {
        val bootLocked = !guestReady && !guestHalted
        if (toolbarCollapsed) {
            buttonRects = emptyList()
            val tr = RectF(canvas.width - 176f, canvas.height - 96f, canvas.width - 20f, canvas.height - 20f)
            toggleRect = tr
            toolbarBgPaint.color = Color.argb(185, 12, 18, 28)
            canvas.drawRoundRect(tr, 34f, 34f, toolbarBgPaint)
            canvas.drawRoundRect(tr, 34f, 34f, toolbarStrokePaint)
            toolbarTextPaint.color = Color.WHITE
            toolbarTextPaint.textSize = 28f
            val ty = tr.centerY() - (toolbarTextPaint.ascent() + toolbarTextPaint.descent()) * 0.5f
            canvas.drawText("MENU ▲", tr.centerX(), ty, toolbarTextPaint)
            toolbarTextPaint.textSize = 30f
            return
        }
        val labels = listOf(
            "BACK" to "BACK", "HOME" to "HOME", "REC" to "REC",
            "FULL" to "FULL", "VOL" to "VOL", "LOCK" to (if (locked) "WAKE" else "LOCK"), "OFF" to (if (guestHalted) "BOOT" else "OFF"),
        )
        val bw = 148f
        val bh = 112f
        val gap = 8f
        val toggleW = 64f
        val total = labels.size * bw + (labels.size - 1) * gap + gap + toggleW
        val x0 = (canvas.width - total) * 0.5f
        val y0 = canvas.height - bh - 16f
        val rects = ArrayList<Pair<String, RectF>>(labels.size)
        toolbarTextPaint.textSize = 30f
        for ((i, item) in labels.withIndex()) {
            val r = RectF(x0 + i * (bw + gap), y0, x0 + i * (bw + gap) + bw, y0 + bh)
            rects.add(item.first to r)
            val disabled = (item.first == "OFF" && bootLocked) || shuttingDown
            toolbarBgPaint.color = if (disabled) Color.argb(120, 30, 34, 42) else Color.argb(180, 12, 18, 28)
            canvas.drawRoundRect(r, 38f, 38f, toolbarBgPaint)
            canvas.drawRoundRect(r, 38f, 38f, toolbarStrokePaint)
            toolbarTextPaint.color = if (disabled) Color.argb(90, 220, 230, 240) else Color.WHITE
            val ty = r.centerY() - (toolbarTextPaint.ascent() + toolbarTextPaint.descent()) * 0.5f
            canvas.drawText(item.second, r.centerX(), ty, toolbarTextPaint)
        }
        val tr = RectF(x0 + labels.size * bw + (labels.size - 1) * gap + gap, y0,
            x0 + total, y0 + bh)
        toggleRect = tr
        toolbarBgPaint.color = Color.argb(180, 12, 18, 28)
        canvas.drawRoundRect(tr, 30f, 30f, toolbarBgPaint)
        canvas.drawRoundRect(tr, 30f, 30f, toolbarStrokePaint)
        toolbarTextPaint.color = Color.WHITE
        toolbarTextPaint.textSize = 24f
        val tty = tr.centerY() - (toolbarTextPaint.ascent() + toolbarTextPaint.descent()) * 0.5f
        canvas.drawText("▼", tr.centerX(), tty, toolbarTextPaint)
        toolbarTextPaint.textSize = 30f
        toolbarTextPaint.color = Color.WHITE
        buttonRects = rects
    }

    private fun drawLoadingScreen(canvas: Canvas) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        canvas.drawColor(Color.rgb(8, 11, 18))
        canvas.drawText("WerewolfOS GSI", w * 0.5f, h * 0.42f, loaderTitlePaint)
        val elapsed = SystemClock.elapsedRealtime() - bootStartMs
        val progress = if (guestHalted) 0f else minOf(0.94f, elapsed / 52000f)
        val bw = w * 0.62f
        val bh = 18f
        val left = (w - bw) * 0.5f
        val top = h * 0.48f
        canvas.drawRoundRect(RectF(left, top, left + bw, top + bh), 9f, 9f, loaderBarBgPaint)
        val fillW = (bw * progress).coerceAtLeast(18f)
        canvas.drawRoundRect(RectF(left, top, left + fillW, top + bh), 9f, 9f, loaderBarFillPaint)
        val pct = (progress * 100f).toInt()
        val sub = when {
            guestHalted -> "System halted — press BOOT"
            else -> "Booting crDroid GSI... ${pct}%"
        }
        canvas.drawText(sub, w * 0.5f, top + 78f, loaderSubPaint)
        canvas.drawText("sync: host time · battery · wifi · sound", w * 0.5f, top + 124f, loaderSubPaint)
    }

    private fun drawLockedScreen(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        canvas.drawText("Locked", w * 0.5f, h * 0.45f, loaderTitlePaint)
        canvas.drawText("tap to wake", w * 0.5f, h * 0.45f + 72f, loaderSubPaint)
    }

    private fun drawGsiWallpaper(canvas: Canvas) {
        if (!gsiWallpaperLoaded) {
            gsiWallpaperLoaded = true
            gsiWallpaper = runCatching {
                context.assets.open("silver/gsi_default_wallpaper.png").use { ins ->
                    android.graphics.BitmapFactory.decodeStream(ins)
                }
            }.getOrNull()
        }
        val bmp = gsiWallpaper ?: return
        val cw = canvas.width.toFloat()
        val ch = canvas.height.toFloat()
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        // Center-crop like a real Android wallpaper (fills the screen).
        val scale = maxOf(cw / bw, ch / bh)
        val dw = bw * scale
        val dh = bh * scale
        val left = (cw - dw) * 0.5f
        val top = (ch - dh) * 0.5f
        paint.isFilterBitmap = true
        canvas.drawBitmap(bmp, null, android.graphics.RectF(left, top, left + dw, top + dh), paint)
        paint.isFilterBitmap = false
    }

    private fun drawMirror(canvas: Canvas, clearBackground: Boolean = true): Boolean {
        if (!mirrorValid || mirrorW <= 0 || mirrorH <= 0) return false
        val cw = canvas.width
        val ch = canvas.height
        if (clearBackground) canvas.drawColor(Color.BLACK)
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

    private fun prepareGsiDesktop() {
        if (desktopAppsLoaded) return
        desktopAppsLoaded = true
        wallpaperDrawable = runCatching { WallpaperManager.getInstance(context).drawable }.getOrNull()
        runCatching {
            File(sfs, "host-desktop.txt").writeText(
                "mode=gsi apps=${gsiApps.size} dock=${gsiDock.joinToString(",") { it.label }} " +
                    "grid=${gsiGrid.joinToString(",") { it.label }} wallpaper=${wallpaperDrawable != null}\n",
            )
        }
    }

    private fun desktopLabel(label: String, maxChars: Int): String {
        return if (label.length <= maxChars) label else label.substring(0, maxChars - 1) + "…"
    }

    private fun drawHostStatusIcons(canvas: Canvas, mw: Float) {
        val y = 42f
        desktopPaint.style = Paint.Style.FILL
        desktopPaint.strokeCap = Paint.Cap.ROUND
        desktopPaint.strokeJoin = Paint.Join.ROUND
        // Battery percentage + outline
        val lvl = hostBatteryLevel.coerceIn(0, 100)
        desktopTextPaint.textAlign = Paint.Align.RIGHT
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        desktopTextPaint.textSize = 30f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText("$lvl%", mw - 124f, y + 11f, desktopTextPaint)
        desktopPaint.style = Paint.Style.STROKE
        desktopPaint.strokeWidth = 4f
        desktopPaint.color = Color.WHITE
        val bx = mw - 112f
        canvas.drawRoundRect(RectF(bx, y - 16f, bx + 70f, y + 18f), 8f, 8f, desktopPaint)
        desktopPaint.style = Paint.Style.FILL
        canvas.drawRoundRect(RectF(bx + 72f, y - 6f, bx + 79f, y + 8f), 3f, 3f, desktopPaint)
        desktopPaint.color = if (lvl <= 20) Color.rgb(244, 67, 54) else Color.rgb(102, 187, 106)
        val fw = 62f * lvl / 100f
        if (fw > 2f) canvas.drawRoundRect(RectF(bx + 4f, y - 12f, bx + 4f + fw, y + 14f), 5f, 5f, desktopPaint)
        // Wi-Fi arcs
        val wx = bx - 94f
        val wy = y + 14f
        desktopPaint.color = Color.WHITE
        desktopPaint.style = Paint.Style.STROKE
        desktopPaint.strokeWidth = 5f
        for (r in floatArrayOf(36f, 24f, 12f)) {
            canvas.drawArc(RectF(wx - r, wy - r, wx + r, wy + r), -135f, 90f, false, desktopPaint)
        }
        desktopPaint.style = Paint.Style.FILL
        canvas.drawCircle(wx, wy - 2f, 4.5f, desktopPaint)
        // Signal bars
        val sx = wx - 86f
        desktopPaint.color = 0x88FFFFFF.toInt()
        var bar = 0
        while (bar < 4) {
            val bh = 10f + bar * 8f
            desktopPaint.color = if (hostMobile == 1 || true) Color.WHITE else 0x55FFFFFF.toInt()
            canvas.drawRoundRect(RectF(sx + bar * 13f, wy - bh, sx + bar * 13f + 8f, wy), 2f, 2f, desktopPaint)
            bar++
        }
    }

    private fun drawGsiIcon(canvas: Canvas, app: GsiApp, left: Float, top: Float, size: Float) {
        val s = size
        val cx = left + s / 2f
        val cy = top + s / 2f
        desktopPaint.style = Paint.Style.FILL
        desktopPaint.shader = null
        desktopPaint.color = app.bg
        canvas.drawRoundRect(RectF(left, top, left + s, top + s), s * 0.27f, s * 0.27f, desktopPaint)
        desktopPaint.color = app.fg
        desktopPaint.strokeWidth = s * 0.075f
        desktopPaint.strokeCap = Paint.Cap.ROUND
        desktopPaint.strokeJoin = Paint.Join.ROUND
        fun px(n: Float) = cx + n * s
        fun py(n: Float) = cy + n * s
        when (app.id) {
            "phone" -> {
                val p = android.graphics.Path()
                p.moveTo(px(-0.24f), py(-0.30f))
                p.lineTo(px(-0.33f), py(-0.17f))
                p.quadTo(px(-0.27f), py(0.13f), px(0.05f), py(0.31f))
                p.quadTo(px(0.17f), py(0.37f), px(0.28f), py(0.28f))
                p.lineTo(px(0.34f), py(0.18f))
                p.lineTo(px(0.19f), py(0.07f))
                p.lineTo(px(0.09f), py(0.16f))
                p.quadTo(px(-0.07f), py(0.06f), px(-0.15f), py(-0.10f))
                p.lineTo(px(-0.06f), py(-0.21f))
                p.close()
                desktopPaint.style = Paint.Style.FILL
                canvas.drawPath(p, desktopPaint)
            }
            "messages" -> {
                canvas.drawRoundRect(RectF(px(-0.31f), py(-0.26f), px(0.31f), py(0.15f)), s * 0.13f, s * 0.13f, desktopPaint)
                val p = android.graphics.Path()
                p.moveTo(px(-0.17f), py(0.13f))
                p.lineTo(px(-0.25f), py(0.32f))
                p.lineTo(px(0.02f), py(0.15f))
                p.close()
                canvas.drawPath(p, desktopPaint)
                desktopPaint.color = app.bg
                for (dx in floatArrayOf(-0.13f, 0f, 0.13f)) canvas.drawCircle(px(dx), py(-0.055f), s * 0.04f, desktopPaint)
            }
            "contacts" -> {
                canvas.drawCircle(px(0f), py(-0.12f), s * 0.145f, desktopPaint)
                canvas.drawArc(RectF(px(-0.31f), py(0.04f), px(0.31f), py(0.48f)), 180f, 180f, true, desktopPaint)
            }
            "camera" -> {
                canvas.drawRoundRect(RectF(px(-0.33f), py(-0.19f), px(0.33f), py(0.25f)), s * 0.09f, s * 0.09f, desktopPaint)
                canvas.drawRoundRect(RectF(px(-0.13f), py(-0.28f), px(0.11f), py(-0.16f)), s * 0.04f, s * 0.04f, desktopPaint)
                desktopPaint.style = Paint.Style.STROKE
                desktopPaint.color = app.bg
                desktopPaint.strokeWidth = s * 0.06f
                canvas.drawCircle(px(0f), py(0.03f), s * 0.13f, desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                desktopPaint.color = app.fg
                canvas.drawCircle(px(0.21f), py(-0.09f), s * 0.03f, desktopPaint)
            }
            "gallery" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawRoundRect(RectF(px(-0.30f), py(-0.24f), px(0.30f), py(0.24f)), s * 0.06f, s * 0.06f, desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(px(0.15f), py(-0.11f), s * 0.055f, desktopPaint)
                val p = android.graphics.Path()
                p.moveTo(px(-0.24f), py(0.17f))
                p.lineTo(px(-0.06f), py(-0.04f))
                p.lineTo(px(0.05f), py(0.09f))
                p.lineTo(px(0.13f), py(0.01f))
                p.lineTo(px(0.26f), py(0.17f))
                p.close()
                canvas.drawPath(p, desktopPaint)
            }
            "clock" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawCircle(cx, cy, s * 0.29f, desktopPaint)
                canvas.drawLine(cx, cy, cx, py(-0.17f), desktopPaint)
                canvas.drawLine(cx, cy, px(0.14f), py(0.05f), desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, s * 0.045f, desktopPaint)
            }
            "calculator" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawRoundRect(RectF(px(-0.25f), py(-0.30f), px(0.25f), py(0.30f)), s * 0.07f, s * 0.07f, desktopPaint)
                canvas.drawLine(px(-0.14f), py(-0.16f), px(0.14f), py(-0.16f), desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                for (r in 0..2) for (c in 0..2) {
                    canvas.drawCircle(px(-0.13f + c * 0.13f), py(-0.01f + r * 0.11f), s * 0.028f, desktopPaint)
                }
            }
            "calendar" -> {
                desktopPaint.color = app.fg
                canvas.save()
                val clip = android.graphics.Path()
                clip.addRoundRect(RectF(left, top, left + s, top + s), s * 0.27f, s * 0.27f, android.graphics.Path.Direction.CW)
                canvas.clipPath(clip)
                canvas.drawRect(left, top, left + s, top + s * 0.27f, desktopPaint)
                canvas.restore()
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                desktopTextPaint.textSize = s * 0.40f
                desktopTextPaint.color = 0xFF202124.toInt()
                canvas.drawText("18", cx, top + s * 0.73f, desktopTextPaint)
            }
            "settings" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawCircle(cx, cy, s * 0.17f, desktopPaint)
                desktopPaint.strokeWidth = s * 0.085f
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    canvas.drawLine(
                        cx + Math.cos(a).toFloat() * s * 0.25f, cy + Math.sin(a).toFloat() * s * 0.25f,
                        cx + Math.cos(a).toFloat() * s * 0.33f, cy + Math.sin(a).toFloat() * s * 0.33f,
                        desktopPaint,
                    )
                }
                desktopPaint.strokeWidth = s * 0.075f
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, s * 0.065f, desktopPaint)
            }
            "files" -> {
                canvas.drawRoundRect(RectF(px(-0.32f), py(-0.17f), px(0.32f), py(0.27f)), s * 0.08f, s * 0.08f, desktopPaint)
                canvas.drawRoundRect(RectF(px(-0.32f), py(-0.27f), px(-0.08f), py(-0.11f)), s * 0.05f, s * 0.05f, desktopPaint)
            }
            "music" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawLine(px(-0.13f), py(0.18f), px(-0.13f), py(-0.22f), desktopPaint)
                canvas.drawLine(px(0.20f), py(0.12f), px(0.20f), py(-0.29f), desktopPaint)
                canvas.drawLine(px(-0.13f), py(-0.22f), px(0.20f), py(-0.29f), desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(px(-0.21f), py(0.19f), s * 0.085f, desktopPaint)
                canvas.drawCircle(px(0.12f), py(0.13f), s * 0.085f, desktopPaint)
            }
            "browser" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawCircle(cx, cy, s * 0.29f, desktopPaint)
                canvas.drawOval(RectF(px(-0.13f), py(-0.29f), px(0.13f), py(0.29f)), desktopPaint)
                canvas.drawLine(px(-0.29f), cy, px(0.29f), cy, desktopPaint)
            }
            "recorder" -> {
                desktopPaint.style = Paint.Style.FILL
                canvas.drawRoundRect(RectF(px(-0.11f), py(-0.31f), px(0.11f), py(0.08f)), s * 0.11f, s * 0.11f, desktopPaint)
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawArc(RectF(px(-0.21f), py(-0.04f), px(0.21f), py(0.27f)), 0f, 180f, false, desktopPaint)
                canvas.drawLine(cx, py(0.27f), cx, py(0.35f), desktopPaint)
                canvas.drawLine(px(-0.14f), py(0.35f), px(0.14f), py(0.35f), desktopPaint)
            }
            "email" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawRoundRect(RectF(px(-0.31f), py(-0.21f), px(0.31f), py(0.21f)), s * 0.06f, s * 0.06f, desktopPaint)
                val p = android.graphics.Path()
                p.moveTo(px(-0.31f), py(-0.19f))
                p.lineTo(cx, py(0.05f))
                p.lineTo(px(0.31f), py(-0.19f))
                canvas.drawPath(p, desktopPaint)
            }
            "weather" -> {
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(px(-0.03f), py(-0.03f), s * 0.14f, desktopPaint)
                desktopPaint.style = Paint.Style.STROKE
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    canvas.drawLine(
                        cx + Math.cos(a).toFloat() * s * 0.22f, cy + Math.sin(a).toFloat() * s * 0.22f,
                        cx + Math.cos(a).toFloat() * s * 0.32f, cy + Math.sin(a).toFloat() * s * 0.32f,
                        desktopPaint,
                    )
                }
            }
            "maps" -> {
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx, py(-0.08f), s * 0.17f, desktopPaint)
                val p = android.graphics.Path()
                p.moveTo(px(-0.13f), py(0.02f))
                p.lineTo(cx, py(0.31f))
                p.lineTo(px(0.13f), py(0.02f))
                p.close()
                canvas.drawPath(p, desktopPaint)
                desktopPaint.color = app.bg
                canvas.drawCircle(cx, py(-0.08f), s * 0.065f, desktopPaint)
            }
            "notes" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawRoundRect(RectF(px(-0.25f), py(-0.29f), px(0.25f), py(0.29f)), s * 0.07f, s * 0.07f, desktopPaint)
                for (i in 0 until 3) canvas.drawLine(px(-0.14f), py(-0.12f + i * 0.13f), px(0.14f), py(-0.12f + i * 0.13f), desktopPaint)
            }
            "radio" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawRoundRect(RectF(px(-0.31f), py(-0.08f), px(0.31f), py(0.27f)), s * 0.07f, s * 0.07f, desktopPaint)
                canvas.drawLine(px(-0.18f), py(-0.08f), px(0.12f), py(-0.31f), desktopPaint)
                canvas.drawLine(px(0.06f), py(0.03f), px(0.22f), py(0.03f), desktopPaint)
                canvas.drawLine(px(0.06f), py(0.14f), px(0.22f), py(0.14f), desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(px(-0.13f), py(0.10f), s * 0.075f, desktopPaint)
            }
            "downloads" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawLine(cx, py(-0.27f), cx, py(0.12f), desktopPaint)
                val p = android.graphics.Path()
                p.moveTo(px(-0.15f), py(-0.02f))
                p.lineTo(cx, py(0.13f))
                p.lineTo(px(0.15f), py(-0.02f))
                canvas.drawPath(p, desktopPaint)
                val t = android.graphics.Path()
                t.moveTo(px(-0.27f), py(0.13f))
                t.lineTo(px(-0.27f), py(0.28f))
                t.lineTo(px(0.27f), py(0.28f))
                t.lineTo(px(0.27f), py(0.13f))
                canvas.drawPath(t, desktopPaint)
            }
            "themes" -> {
                desktopPaint.style = Paint.Style.STROKE
                canvas.drawCircle(cx, cy, s * 0.27f, desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                desktopPaint.color = app.bg
                canvas.drawCircle(px(0.13f), py(0.15f), s * 0.085f, desktopPaint)
                desktopPaint.color = app.fg
                canvas.drawCircle(px(-0.10f), py(-0.05f), s * 0.055f, desktopPaint)
                canvas.drawCircle(px(0.04f), py(-0.12f), s * 0.055f, desktopPaint)
                canvas.drawCircle(px(0.15f), py(-0.02f), s * 0.055f, desktopPaint)
            }
            else -> {
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.textSize = s * 0.36f
                desktopTextPaint.color = app.fg
                canvas.drawText(app.label.firstOrNull()?.toString() ?: "G", cx, cy + s * 0.12f, desktopTextPaint)
            }
        }
        desktopPaint.style = Paint.Style.FILL
        desktopPaint.strokeCap = Paint.Cap.BUTT
        desktopPaint.strokeJoin = Paint.Join.MITER
    }

    private fun drawDesktopPageMain(canvas: Canvas, mw: Float, hits: MutableList<DesktopHit>?) {
        val now = Date()
        val timeText = SimpleDateFormat("HH:mm", Locale.US).format(now)
        val dateText = SimpleDateFormat("EEE, MMM d", Locale.US).format(now)
        desktopTextPaint.textAlign = Paint.Align.CENTER
        desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        desktopTextPaint.textSize = 150f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText(timeText, mw * 0.5f, 340f, desktopTextPaint)
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        desktopTextPaint.textSize = 40f
        desktopTextPaint.color = 0xFFDADDE8.toInt()
        canvas.drawText(dateText, mw * 0.5f, 408f, desktopTextPaint)

        desktopPaint.color = 0x30FFFFFF
        canvas.drawRoundRect(RectF(90f, 462f, mw - 90f, 574f), 56f, 56f, desktopPaint)
        desktopTextPaint.textAlign = Paint.Align.LEFT
        desktopTextPaint.textSize = 36f
        desktopTextPaint.color = 0xFFE6E9F2.toInt()
        canvas.drawText("Search GSI apps", 194f, 532f, desktopTextPaint)
        desktopPaint.color = 0xFFD8DCE8.toInt()
        desktopPaint.style = Paint.Style.STROKE
        desktopPaint.strokeWidth = 5f
        canvas.drawCircle(138f, 518f, 17f, desktopPaint)
        canvas.drawLine(150f, 531f, 166f, 547f, desktopPaint)
        desktopPaint.style = Paint.Style.FILL

        val cols = 4
        val margin = 80f
        val cellW = (mw - 2f * margin) / cols
        val iconSize = minOf(150f, cellW * 0.56f)
        val gridTop = 690f
        val rowH = 320f
        val count = minOf(gsiGrid.size, 16)
        for (idx in 0 until count) {
            val row = idx / cols
            val col = idx % cols
            val cx = margin + cellW * (col + 0.5f)
            val topY = gridTop + row * rowH
            val app = gsiGrid[idx]
            drawGsiIcon(canvas, app, cx - iconSize / 2f, topY, iconSize)
            desktopTextPaint.textAlign = Paint.Align.CENTER
            desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            desktopTextPaint.textSize = 30f
            desktopTextPaint.color = Color.WHITE
            canvas.drawText(desktopLabel(app.label, 13), cx, topY + iconSize + 42f, desktopTextPaint)
            hits?.add(DesktopHit(app, cx - cellW * 0.46f, topY - 12f, cx + cellW * 0.46f, topY + iconSize + 58f))
        }
    }

    private fun drawDesktopPageWidgets(canvas: Canvas, mw: Float, hits: MutableList<DesktopHit>?) {
        val now = Date()
        // Clock + weather card
        drawGsiCard(canvas, 80f, 150f, mw - 80f, 590f, 0x26FFFFFF)
        desktopTextPaint.textAlign = Paint.Align.LEFT
        desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        desktopTextPaint.textSize = 150f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText(SimpleDateFormat("HH:mm", Locale.US).format(now), 140f, 370f, desktopTextPaint)
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        desktopTextPaint.textSize = 38f
        desktopTextPaint.color = 0xFFD5D9E4.toInt()
        canvas.drawText(SimpleDateFormat("EEEE, MMMM d", Locale.US).format(now), 146f, 465f, desktopTextPaint)
        desktopTextPaint.textAlign = Paint.Align.RIGHT
        desktopTextPaint.textSize = 120f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText("+2°", mw - 150f, 350f, desktopTextPaint)
        desktopTextPaint.textSize = 34f
        desktopTextPaint.color = 0xFFB8BECC.toInt()
        canvas.drawText("Moscow · Cloudy", mw - 150f, 430f, desktopTextPaint)

        // Calendar card
        drawGsiCard(canvas, 80f, 630f, 605f, 1030f, 0x22FFFFFF)
        desktopTextPaint.textAlign = Paint.Align.LEFT
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        desktopTextPaint.textSize = 40f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText("Today", 130f, 705f, desktopTextPaint)
        desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        desktopTextPaint.textSize = 110f
        canvas.drawText(SimpleDateFormat("d", Locale.US).format(now), 130f, 860f, desktopTextPaint)
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        desktopTextPaint.textSize = 34f
        desktopTextPaint.color = 0xFFB8BECC.toInt()
        canvas.drawText(SimpleDateFormat("MMMM · EEEE", Locale.US).format(now), 130f, 930f, desktopTextPaint)
        canvas.drawText("No events today", 130f, 985f, desktopTextPaint)

        // System status card
        drawGsiCard(canvas, 635f, 630f, mw - 80f, 1030f, 0x22FFFFFF)
        desktopTextPaint.textAlign = Paint.Align.LEFT
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        desktopTextPaint.textSize = 40f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText("System status", 685f, 705f, desktopTextPaint)
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        desktopTextPaint.textSize = 34f
        desktopTextPaint.color = 0xFFD5D9E4.toInt()
        val lines = listOf(
            "Battery  ${hostBatteryLevel}% · host",
            "Wi-Fi  ${if (hostWifi == 1) "Connected" else "Off"}",
            "Mobile  ${if (hostMobile == 1) "Connected" else "Off"}",
            "GSI apps  ${gsiApps.size} system apps",
        )
        var ly = 785f
        for (line in lines) {
            canvas.drawText(line, 685f, ly, desktopTextPaint)
            ly += 62f
        }

        // Quick GSI shortcuts
        drawGsiCard(canvas, 80f, 1070f, mw - 80f, 1430f, 0x22FFFFFF)
        val quickIds = listOf("clock", "calculator", "settings", "files")
        val cellW = (mw - 160f) / 4f
        for ((i, id) in quickIds.withIndex()) {
            val app = gsiApps.firstOrNull { it.id == id } ?: continue
            val cx = 80f + cellW * (i + 0.5f)
            val topY = 1125f
            val size = 128f
            drawGsiIcon(canvas, app, cx - size / 2f, topY, size)
            desktopTextPaint.textAlign = Paint.Align.CENTER
            desktopTextPaint.textSize = 30f
            desktopTextPaint.color = Color.WHITE
            canvas.drawText(app.label, cx, topY + size + 40f, desktopTextPaint)
            hits?.add(DesktopHit(app, cx - cellW * 0.46f, topY - 12f, cx + cellW * 0.46f, topY + size + 55f))
        }

        // GSI info card
        drawGsiCard(canvas, 80f, 1470f, mw - 80f, 1790f, 0x1EFFFFFF)
        desktopTextPaint.textAlign = Paint.Align.LEFT
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        desktopTextPaint.textSize = 44f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText("WerewolfOS GSI", 135f, 1550f, desktopTextPaint)
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        desktopTextPaint.textSize = 32f
        desktopTextPaint.color = 0xFFB8BECC.toInt()
        canvas.drawText("Android 16 · built-in GSI system apps", 135f, 1615f, desktopTextPaint)
        canvas.drawText("Host provides only wallpaper, time, battery and network.", 135f, 1675f, desktopTextPaint)
        canvas.drawText("No host applications or host app data are used.", 135f, 1730f, desktopTextPaint)
    }

    private fun drawDesktopPageAllApps(canvas: Canvas, mw: Float, hits: MutableList<DesktopHit>?) {
        desktopTextPaint.textAlign = Paint.Align.LEFT
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        desktopTextPaint.textSize = 54f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText("All GSI apps", 80f, 210f, desktopTextPaint)
        val cols = 4
        val margin = 70f
        val cellW = (mw - 2f * margin) / cols
        val iconSize = 124f
        val gridTop = 300f
        val rowH = 258f
        for ((idx, app) in gsiApps.withIndex()) {
            val row = idx / cols
            val col = idx % cols
            val cx = margin + cellW * (col + 0.5f)
            val topY = gridTop + row * rowH
            drawGsiIcon(canvas, app, cx - iconSize / 2f, topY, iconSize)
            desktopTextPaint.textAlign = Paint.Align.CENTER
            desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            desktopTextPaint.textSize = 27f
            desktopTextPaint.color = Color.WHITE
            canvas.drawText(desktopLabel(app.label, 13), cx, topY + iconSize + 36f, desktopTextPaint)
            hits?.add(DesktopHit(app, cx - cellW * 0.46f, topY - 10f, cx + cellW * 0.46f, topY + iconSize + 50f))
        }
    }

    private fun drawDesktop(canvas: Canvas) {
        prepareGsiDesktop()
        canvas.drawColor(Color.rgb(8, 10, 15))
        val mw = (if (mirrorW > 0) mirrorW else MIRROR_MAX_W).toFloat()
        val mh = (if (mirrorH > 0) mirrorH else MIRROR_MAX_H).toFloat()
        val cw = canvas.width.toFloat()
        val ch = canvas.height.toFloat()
        val scale = minOf(cw / mw, ch / mh)
        val dw = mw * scale
        val dh = mh * scale
        val ox = (cw - dw) * 0.5f
        val oy = (ch - dh) * 0.5f
        canvas.save()
        canvas.translate(ox, oy)
        canvas.scale(scale, scale)

        val wp = wallpaperDrawable
        if (wp != null) {
            wp.setBounds(0, 0, mw.toInt(), mh.toInt())
            runCatching { wp.draw(canvas) }.onFailure {
                desktopPaint.color = Color.WHITE
                desktopPaint.shader = android.graphics.LinearGradient(
                    0f, 0f, 0f, mh,
                    intArrayOf(Color.rgb(24, 29, 43), Color.rgb(11, 17, 29), Color.rgb(5, 8, 16)),
                    floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, mw, mh, desktopPaint)
                desktopPaint.shader = null
            }
        } else {
            desktopPaint.color = Color.WHITE
            desktopPaint.shader = android.graphics.LinearGradient(
                0f, 0f, 0f, mh,
                intArrayOf(Color.rgb(24, 29, 43), Color.rgb(11, 17, 29), Color.rgb(5, 8, 16)),
                floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP,
            )
            canvas.drawRect(0f, 0f, mw, mh, desktopPaint)
            desktopPaint.shader = null
        }
        desktopPaint.color = 0x44000000
        canvas.drawRect(0f, 0f, mw, mh, desktopPaint)
        drawHostStatusIcons(canvas, mw)

        val hits = ArrayList<DesktopHit>()
        for (page in 0..2) {
            val shift = (page - desktopPage) * mw + desktopSwipeOffset
            if (shift <= -mw || shift >= mw) continue
            val collect = (page == desktopPage) && kotlin.math.abs(desktopSwipeOffset) < 1f
            canvas.save()
            canvas.translate(shift, 0f)
            when (page) {
                0 -> drawDesktopPageMain(canvas, mw, if (collect) hits else null)
                1 -> drawDesktopPageWidgets(canvas, mw, if (collect) hits else null)
                else -> drawDesktopPageAllApps(canvas, mw, if (collect) hits else null)
            }
            canvas.restore()
        }

        // Page dots
        val dotY = 1988f
        for (i in 0..2) {
            desktopPaint.color = if (i == desktopPage) 0xFFFFFFFF.toInt() else 0x55FFFFFF
            canvas.drawCircle(mw * 0.5f + (i - 1) * 26f, dotY, if (i == desktopPage) 8f else 7f, desktopPaint)
        }

        // Dock (fixed across pages)
        desktopPaint.color = 0x33252A3A
        canvas.drawRoundRect(RectF(70f, 2330f, mw - 70f, 2674f), 126f, 126f, desktopPaint)
        val margin = 80f
        val cellW = (mw - 2f * margin) / 4f
        val dockIcon = 138f
        for (idx in gsiDock.indices) {
            if (idx >= 4) break
            val cx = margin + cellW * (idx + 0.5f)
            val cy = 2498f
            val app = gsiDock[idx]
            drawGsiIcon(canvas, app, cx - dockIcon / 2f, cy - dockIcon / 2f, dockIcon)
            hits.add(DesktopHit(app, cx - cellW * 0.46f, cy - dockIcon * 0.65f, cx + cellW * 0.46f, cy + dockIcon * 0.65f))
        }

        // Gesture navigation pill
        desktopPaint.color = 0xCCFFFFFF.toInt()
        canvas.drawRoundRect(RectF(mw * 0.5f - 130f, 2728f, mw * 0.5f + 130f, 2742f), 7f, 7f, desktopPaint)
        canvas.restore()
        desktopHits = hits
    }

    private fun drawGsiCard(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, fill: Int) {
        desktopPaint.style = Paint.Style.FILL
        desktopPaint.color = fill
        canvas.drawRoundRect(RectF(left, top, right, bottom), 34f, 34f, desktopPaint)
    }

    private fun drawGsiApp(canvas: Canvas, app: GsiApp) {
        prepareGsiDesktop()
        canvas.drawColor(Color.BLACK)
        val mw = (if (mirrorW > 0) mirrorW else MIRROR_MAX_W).toFloat()
        val mh = (if (mirrorH > 0) mirrorH else MIRROR_MAX_H).toFloat()
        val cw = canvas.width.toFloat()
        val ch = canvas.height.toFloat()
        val scale = minOf(cw / mw, ch / mh)
        val dw = mw * scale
        val dh = mh * scale
        val ox = (cw - dw) * 0.5f
        val oy = (ch - dh) * 0.5f
        canvas.save()
        canvas.translate(ox, oy)
        canvas.scale(scale, scale)

        if (app.id == "gallery" && wallpaperDrawable != null) {
            wallpaperDrawable!!.setBounds(0, 0, mw.toInt(), mh.toInt())
            runCatching { wallpaperDrawable!!.draw(canvas) }
            desktopPaint.color = 0x55000000
            canvas.drawRect(0f, 0f, mw, mh, desktopPaint)
        } else {
            val r = (app.bg shr 16) and 0xFF
            val g = (app.bg shr 8) and 0xFF
            val b = app.bg and 0xFF
            val topCol = Color.rgb((r * 0.20f + 10).toInt().coerceIn(0, 255), (g * 0.20f + 12).toInt().coerceIn(0, 255), (b * 0.20f + 18).toInt().coerceIn(0, 255))
            val botCol = Color.rgb(8, 10, 15)
            desktopPaint.color = Color.WHITE
            desktopPaint.shader = android.graphics.LinearGradient(0f, 0f, 0f, mh, topCol, botCol, android.graphics.Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, mw, mh, desktopPaint)
            desktopPaint.shader = null
        }
        drawHostStatusIcons(canvas, mw)

        // Header: back button + app title
        desktopPaint.style = Paint.Style.FILL
        desktopPaint.color = 0x33FFFFFF
        canvas.drawCircle(112f, 166f, 46f, desktopPaint)
        desktopPaint.color = Color.WHITE
        desktopPaint.style = Paint.Style.STROKE
        desktopPaint.strokeWidth = 7f
        desktopPaint.strokeCap = Paint.Cap.ROUND
        desktopPaint.strokeJoin = Paint.Join.ROUND
        val bp = android.graphics.Path()
        bp.moveTo(124f, 140f)
        bp.lineTo(98f, 166f)
        bp.lineTo(124f, 192f)
        canvas.drawPath(bp, desktopPaint)
        desktopPaint.style = Paint.Style.FILL
        desktopTextPaint.textAlign = Paint.Align.LEFT
        desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        desktopTextPaint.textSize = 56f
        desktopTextPaint.color = Color.WHITE
        canvas.drawText(app.label, 190f, 186f, desktopTextPaint)

        val now = Date()
        when (app.id) {
            "clock" -> {
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                desktopTextPaint.textSize = 210f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText(SimpleDateFormat("HH:mm", Locale.US).format(now), mw * 0.5f, 760f, desktopTextPaint)
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                desktopTextPaint.textSize = 48f
                desktopTextPaint.color = 0xFFD5D9E4.toInt()
                canvas.drawText(SimpleDateFormat("EEEE, MMMM d", Locale.US).format(now), mw * 0.5f, 845f, desktopTextPaint)
                desktopTextPaint.textSize = 34f
                desktopTextPaint.color = 0xFFAAB0BF.toInt()
                canvas.drawText("Moscow · GMT+3 · Host timezone", mw * 0.5f, 905f, desktopTextPaint)
                drawGsiCard(canvas, 100f, 1080f, mw - 100f, 1320f, 0x22FFFFFF)
                desktopTextPaint.textAlign = Paint.Align.LEFT
                desktopTextPaint.textSize = 44f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("Alarms", 150f, 1160f, desktopTextPaint)
                desktopTextPaint.textSize = 32f
                desktopTextPaint.color = 0xFFB8BECC.toInt()
                canvas.drawText("No alarms set", 150f, 1250f, desktopTextPaint)
            }
            "calculator" -> {
                drawGsiCard(canvas, 80f, 290f, mw - 80f, 560f, 0x22FFFFFF)
                desktopTextPaint.textAlign = Paint.Align.RIGHT
                desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                desktopTextPaint.textSize = 150f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("0", mw - 130f, 500f, desktopTextPaint)
                val keys = arrayOf(
                    arrayOf("C", "( )", "%", "÷"),
                    arrayOf("7", "8", "9", "×"),
                    arrayOf("4", "5", "6", "−"),
                    arrayOf("1", "2", "3", "+"),
                    arrayOf("0", ".", "⌫", "="),
                )
                val kLeft = 70f
                val kTop = 630f
                val gap = 22f
                val kw = (mw - 140f - gap * 3f) / 4f
                val kh = 190f
                for (r in keys.indices) for (c in keys[r].indices) {
                    val l = kLeft + c * (kw + gap)
                    val t = kTop + r * (kh + gap)
                    val isOp = c == 3 || r == 0
                    drawGsiCard(canvas, l, t, l + kw, t + kh, if (isOp) 0x333A6EA5 else 0x22FFFFFF)
                    desktopTextPaint.textAlign = Paint.Align.CENTER
                    desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    desktopTextPaint.textSize = 58f
                    desktopTextPaint.color = Color.WHITE
                    canvas.drawText(keys[r][c], l + kw / 2f, t + kh / 2f + 20f, desktopTextPaint)
                }
            }
            "settings" -> {
                val rows = listOf(
                    "Network & internet" to "Wi-Fi connected",
                    "Connected devices" to "Bluetooth",
                    "Apps" to "20 GSI system apps",
                    "Battery" to "${hostBatteryLevel}% · Host battery",
                    "Storage" to "64 GB · 18% used",
                    "Sound & vibration" to "Ring",
                    "Display" to "60 Hz",
                    "Wallpaper & style" to "Host wallpaper",
                    "Security & privacy" to "Protected",
                    "About phone" to "WerewolfOS GSI · Android 16",
                )
                var y = 280f
                for ((title, sub) in rows) {
                    drawGsiCard(canvas, 70f, y, mw - 70f, y + 180f, 0x1EFFFFFF)
                    desktopTextPaint.textAlign = Paint.Align.LEFT
                    desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    desktopTextPaint.textSize = 42f
                    desktopTextPaint.color = Color.WHITE
                    canvas.drawText(title, 120f, y + 80f, desktopTextPaint)
                    desktopTextPaint.textSize = 30f
                    desktopTextPaint.color = 0xFFAAB0BF.toInt()
                    canvas.drawText(sub, 120f, y + 136f, desktopTextPaint)
                    desktopTextPaint.textAlign = Paint.Align.RIGHT
                    desktopTextPaint.textSize = 46f
                    desktopTextPaint.color = 0x99FFFFFF.toInt()
                    canvas.drawText("›", mw - 115f, y + 112f, desktopTextPaint)
                    y += 200f
                }
            }
            "gallery" -> {
                desktopPaint.color = 0x66000000
                canvas.drawRoundRect(RectF(70f, 2360f, mw - 70f, 2610f), 40f, 40f, desktopPaint)
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                desktopTextPaint.textSize = 44f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("Wallpaper from host", mw * 0.5f, 2460f, desktopTextPaint)
                desktopTextPaint.textSize = 30f
                desktopTextPaint.color = 0xFFD0D4DE.toInt()
                canvas.drawText("GSI gallery · only wallpaper is shared by host", mw * 0.5f, 2530f, desktopTextPaint)
            }
            "files" -> {
                val rows = listOf("Downloads" to "Built-in storage", "Documents" to "Built-in storage", "DCIM" to "Camera", "Pictures" to "Gallery", "Music" to "Audio", "Android" to "System data")
                var y = 280f
                for ((title, sub) in rows) {
                    drawGsiCard(canvas, 70f, y, mw - 70f, y + 180f, 0x1EFFFFFF)
                    drawGsiIcon(canvas, gsiApps.first { it.id == "files" }, 120f, y + 35f, 110f)
                    desktopTextPaint.textAlign = Paint.Align.LEFT
                    desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    desktopTextPaint.textSize = 42f
                    desktopTextPaint.color = Color.WHITE
                    canvas.drawText(title, 270f, y + 85f, desktopTextPaint)
                    desktopTextPaint.textSize = 30f
                    desktopTextPaint.color = 0xFFAAB0BF.toInt()
                    canvas.drawText(sub, 270f, y + 137f, desktopTextPaint)
                    y += 200f
                }
            }
            "phone" -> {
                drawGsiCard(canvas, 80f, 290f, mw - 80f, 520f, 0x22FFFFFF)
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                desktopTextPaint.textSize = 96f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("+7 900 000-00-00", mw * 0.5f, 440f, desktopTextPaint)
                val keys = arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#")
                val kLeft = 170f
                val kTop = 620f
                val kw = 250f
                val gap = 55f
                for (i in keys.indices) {
                    val r = i / 3
                    val c = i % 3
                    val cx = kLeft + kw / 2f + c * (kw + gap)
                    val cy = kTop + 130f + r * 270f
                    drawGsiCard(canvas, cx - 105f, cy - 105f, cx + 105f, cy + 105f, 0x1EFFFFFF)
                    desktopTextPaint.textAlign = Paint.Align.CENTER
                    desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                    desktopTextPaint.textSize = 78f
                    desktopTextPaint.color = Color.WHITE
                    canvas.drawText(keys[i], cx, cy + 28f, desktopTextPaint)
                }
                drawGsiCard(canvas, mw * 0.5f - 120f, 2220f, mw * 0.5f + 120f, 2460f, 0xFF34A853.toInt())
                drawGsiIcon(canvas, gsiApps.first { it.id == "phone" }, mw * 0.5f - 65f, 2260f, 130f)
            }
            "camera" -> {
                desktopPaint.color = 0xFF000000.toInt()
                canvas.drawRoundRect(RectF(60f, 270f, mw - 60f, 1980f), 42f, 42f, desktopPaint)
                desktopPaint.style = Paint.Style.STROKE
                desktopPaint.strokeWidth = 4f
                desktopPaint.color = 0x55FFFFFF
                for (i in 1..2) {
                    canvas.drawLine(60f + (mw - 120f) * i / 3f, 270f, 60f + (mw - 120f) * i / 3f, 1980f, desktopPaint)
                    canvas.drawLine(60f, 270f + 1710f * i / 3f, mw - 60f, 270f + 1710f * i / 3f, desktopPaint)
                }
                desktopPaint.color = 0xCCFFFFFF.toInt()
                canvas.drawCircle(mw * 0.5f, 1125f, 190f, desktopPaint)
                desktopPaint.style = Paint.Style.FILL
                canvas.drawCircle(mw * 0.5f, 2260f, 105f, desktopPaint)
                desktopPaint.color = 0x33FFFFFF
                canvas.drawCircle(mw * 0.5f - 230f, 2260f, 62f, desktopPaint)
            }
            "music" -> {
                drawGsiCard(canvas, 130f, 330f, mw - 130f, mw - 130f + 200f, app.bg)
                drawGsiIcon(canvas, app, mw * 0.5f - 170f, 760f, 340f)
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                desktopTextPaint.textSize = 56f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("No media playing", mw * 0.5f, 1760f, desktopTextPaint)
                desktopTextPaint.textSize = 32f
                desktopTextPaint.color = 0xFFAAB0BF.toInt()
                canvas.drawText("GSI Music · local library", mw * 0.5f, 1825f, desktopTextPaint)
                desktopPaint.color = 0x33FFFFFF
                canvas.drawRoundRect(RectF(200f, 2020f, mw - 200f, 2030f), 5f, 5f, desktopPaint)
                desktopPaint.color = Color.WHITE
                canvas.drawCircle(340f, 2220f, 52f, desktopPaint)
                canvas.drawCircle(mw - 340f, 2220f, 52f, desktopPaint)
                canvas.drawCircle(mw * 0.5f, 2220f, 78f, desktopPaint)
            }
            "weather" -> {
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                desktopTextPaint.textSize = 220f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("+2°", mw * 0.5f, 760f, desktopTextPaint)
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                desktopTextPaint.textSize = 52f
                canvas.drawText("Moscow", mw * 0.5f, 860f, desktopTextPaint)
                desktopTextPaint.textSize = 34f
                desktopTextPaint.color = 0xFFB8BECC.toInt()
                canvas.drawText("GSI Weather · host timezone", mw * 0.5f, 925f, desktopTextPaint)
                drawGsiCard(canvas, 90f, 1080f, mw - 90f, 1420f, 0x22FFFFFF)
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.textSize = 38f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("Feels like +1°   ·   Humidity 84%   ·   Wind 3 m/s", mw * 0.5f, 1270f, desktopTextPaint)
            }
            "calendar" -> {
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                desktopTextPaint.textSize = 56f
                desktopTextPaint.color = Color.WHITE
                val cal = java.util.Calendar.getInstance()
                canvas.drawText(SimpleDateFormat("MMMM yyyy", Locale.US).format(cal.time), mw * 0.5f, 330f, desktopTextPaint)
                val days = arrayOf("S", "M", "T", "W", "T", "F", "S")
                val cell = (mw - 120f) / 7f
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                desktopTextPaint.textSize = 34f
                desktopTextPaint.color = 0xFFAAB0BF.toInt()
                for (c in 0..6) canvas.drawText(days[c], 60f + cell * (c + 0.5f), 450f, desktopTextPaint)
                val day = cal.clone() as java.util.Calendar
                day.set(java.util.Calendar.DAY_OF_MONTH, 1)
                val firstDow = day.get(java.util.Calendar.DAY_OF_WEEK) - 1
                val maxDay = day.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
                val today = cal.get(java.util.Calendar.DAY_OF_MONTH)
                desktopTextPaint.textSize = 42f
                for (d in 1..maxDay) {
                    val idx = firstDow + d - 1
                    val r = idx / 7
                    val c = idx % 7
                    val cx = 60f + cell * (c + 0.5f)
                    val cy = 540f + r * 210f
                    if (d == today) {
                        desktopPaint.color = app.fg
                        canvas.drawCircle(cx, cy, 60f, desktopPaint)
                    }
                    desktopTextPaint.color = if (d == today) Color.WHITE else 0xFFE8EBF2.toInt()
                    canvas.drawText(d.toString(), cx, cy + 16f, desktopTextPaint)
                }
            }
            "messages" -> {
                drawGsiCard(canvas, 80f, 300f, mw - 80f, 560f, 0x22FFFFFF)
                desktopTextPaint.textAlign = Paint.Align.LEFT
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                desktopTextPaint.textSize = 46f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText("No messages yet", 140f, 410f, desktopTextPaint)
                desktopTextPaint.textSize = 32f
                desktopTextPaint.color = 0xFFAAB0BF.toInt()
                canvas.drawText("GSI Messages · SMS is not connected in sandbox", 140f, 480f, desktopTextPaint)
            }
            "browser" -> {
                drawGsiCard(canvas, 80f, 300f, mw - 80f, 470f, 0x22FFFFFF)
                desktopTextPaint.textAlign = Paint.Align.LEFT
                desktopTextPaint.textSize = 38f
                desktopTextPaint.color = 0xFFDCE0EA.toInt()
                canvas.drawText("about:gsi-home", 150f, 400f, desktopTextPaint)
                val cards = listOf("GSI Start" to "Welcome to the built-in browser", "System info" to "Android 16 · WerewolfOS GSI", "Local pages" to "No host applications or data")
                var y = 560f
                for ((t, sub) in cards) {
                    drawGsiCard(canvas, 80f, y, mw - 80f, y + 200f, 0x1EFFFFFF)
                    desktopTextPaint.textSize = 44f
                    desktopTextPaint.color = Color.WHITE
                    canvas.drawText(t, 140f, y + 88f, desktopTextPaint)
                    desktopTextPaint.textSize = 32f
                    desktopTextPaint.color = 0xFFAAB0BF.toInt()
                    canvas.drawText(sub, 140f, y + 146f, desktopTextPaint)
                    y += 220f
                }
            }
            else -> {
                drawGsiIcon(canvas, app, mw * 0.5f - 150f, 620f, 300f)
                desktopTextPaint.textAlign = Paint.Align.CENTER
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                desktopTextPaint.textSize = 64f
                desktopTextPaint.color = Color.WHITE
                canvas.drawText(app.label, mw * 0.5f, 1080f, desktopTextPaint)
                desktopTextPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                desktopTextPaint.textSize = 36f
                desktopTextPaint.color = 0xFFAAB0BF.toInt()
                canvas.drawText("GSI system app", mw * 0.5f, 1150f, desktopTextPaint)
                drawGsiCard(canvas, 110f, 1300f, mw - 110f, 1700f, 0x1EFFFFFF)
                desktopTextPaint.textSize = 38f
                desktopTextPaint.color = 0xFFD5D9E4.toInt()
                canvas.drawText("Built into the WerewolfOS GSI image.", mw * 0.5f, 1450f, desktopTextPaint)
                desktopTextPaint.textSize = 32f
                desktopTextPaint.color = 0xFFAAB0BF.toInt()
                canvas.drawText("No host applications or host app data are used.", mw * 0.5f, 1530f, desktopTextPaint)
                desktopTextPaint.textSize = 30f
                canvas.drawText("Version 16 · System", mw * 0.5f, 1605f, desktopTextPaint)
            }
        }

        // GSI gesture navigation pill
        desktopPaint.style = Paint.Style.FILL
        desktopPaint.color = 0xCCFFFFFF.toInt()
        canvas.drawRoundRect(RectF(mw * 0.5f - 130f, 2728f, mw * 0.5f + 130f, 2742f), 7f, 7f, desktopPaint)
        canvas.restore()
    }

    private fun findDesktopHit(x: Float, y: Float): DesktopHit? {
        return desktopHits.firstOrNull { x >= it.left && x <= it.right && y >= it.top && y <= it.bottom }
    }

    private fun touchToMirror(x: Float, y: Float): Pair<Float, Float>? {
        val mw = (if (mirrorW > 0) mirrorW else MIRROR_MAX_W).toFloat()
        val mh = (if (mirrorH > 0) mirrorH else MIRROR_MAX_H).toFloat()
        val cw = width.toFloat()
        val ch = height.toFloat()
        if (cw <= 0f || ch <= 0f) return null
        val scale = minOf(cw / mw, ch / mh)
        val left = (cw - mw * scale) * 0.5f
        val top = (ch - mh * scale) * 0.5f
        return Pair((x - left) / scale, (y - top) / scale)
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
        if (haveMirror) {
            if (desktopActive) {
                if (customDesktopEnabled) {
                    val open = openGsiApp
                    if (open != null) drawGsiApp(canvas, open) else drawDesktop(canvas)
                    drawMirror(canvas, clearBackground = false)
                } else {
                    // Real crDroid Launcher3 from the GSI image is the full-screen
                    // base window. Its transparent wallpaper area sits over the
                    // GSI default wallpaper (framework-res default_wallpaper.png).
                    canvas.drawColor(Color.BLACK)
                    drawGsiWallpaper(canvas)
                    drawMirror(canvas, clearBackground = false)
                }
            } else {
                // Real GSI/launcher windows (desktopActive may be false here):
                // draw the GSI default wallpaper behind the transparent mirror.
                canvas.drawColor(Color.BLACK)
                drawGsiWallpaper(canvas)
                drawMirror(canvas, clearBackground = false)
            }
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

    private fun updateDesktopSwipe(event: MotionEvent) {
        val p = touchToMirror(event.x, event.y) ?: return
        val dx = p.first - desktopSwipeStartX
        val dy = p.second - desktopSwipeStartY
        desktopSwipeLastX = dx
        if (!desktopSwipeHorizontal) {
            if (kotlin.math.abs(dx) > 36f && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.15f) {
                desktopSwipeHorizontal = true
                desktopSwipeMoved = true
            } else if (kotlin.math.abs(dy) > 36f) {
                desktopSwipeMoved = true
            }
        }
        if (desktopSwipeHorizontal) {
            val mw = (if (mirrorW > 0) mirrorW else MIRROR_MAX_W).toFloat()
            var off = dx
            if (desktopPage == 0 && off > 0f) off *= 0.25f
            if (desktopPage >= 2 && off < 0f) off *= 0.25f
            off = off.coerceIn(-mw, mw)
            desktopSwipeOffset = off
            synchronized(lock) {
                desktopDirty = true
                mirrorDirty = true
            }
        }
    }

    private fun finishDesktopSwipe(commit: Boolean) {
        if (desktopSwipeHorizontal && commit) {
            val mw = (if (mirrorW > 0) mirrorW else MIRROR_MAX_W).toFloat()
            val threshold = mw * 0.16f
            if (desktopSwipeLastX < -threshold && desktopPage < 2) desktopPage++
            else if (desktopSwipeLastX > threshold && desktopPage > 0) desktopPage--
        }
        desktopSwipeOffset = 0f
        desktopSwipeTracking = false
        desktopSwipeHorizontal = false
        desktopSwipeMoved = false
        desktopSwipeFromIcon = false
        desktopPressActive = false
        desktopDownHit = null
        synchronized(lock) {
            desktopDirty = true
            mirrorDirty = true
        }
    }

    // Two reserved words in the input ring header hold editor generation and input type.
    private var editorGeneration = 0
    private val pollEditor = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            val generation = shared?.getInt(INPUT_OFF + 8) ?: 0
            if (hasWindowFocus() && generation != editorGeneration) {
                editorGeneration = generation
                val imm = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                if (generation == 0) {
                    imm?.hideSoftInputFromWindow(windowToken, 0)
                } else {
                    isFocusableInTouchMode = true
                    requestFocus()
                    imm?.restartInput(this@HostSurfaceView)
                    imm?.showSoftInput(this@HostSurfaceView, 0)
                }
            }
            postDelayed(this, 80)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(pollEditor)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(pollEditor)
        editorGeneration = 0
        super.onDetachedFromWindow()
    }

    override fun onCheckIsTextEditor() = editorGeneration != 0

    override fun onCreateInputConnection(info: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? {
        val generation = editorGeneration
        if (generation == 0) return null
        info.inputType = shared?.getInt(INPUT_OFF + 12)?.takeIf { it != 0 } ?: android.text.InputType.TYPE_CLASS_TEXT
        info.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return object : android.view.inputmethod.BaseInputConnection(this, true) {
            private fun send(type: Int, values: IntArray, arg: Int = 0): Boolean = synchronized(lock) {
                val buf = shared ?: return false
                if (generation != editorGeneration || generation != buf.getInt(INPUT_OFF + 8)) return false
                var head = buf.getInt(INPUT_OFF)
                val free = (buf.getInt(INPUT_OFF + 4) - head - 1 + INPUT_EVENTS) % INPUT_EVENTS
                if (values.size > free) return false
                for (value in values) {
                    val off = INPUT_DATA + head * INPUT_EVENT_SIZE
                    buf.putInt(off, type)
                    buf.putInt(off + 4, value)
                    buf.putInt(off + 8, arg)
                    buf.putInt(off + 12, generation)
                    head = (head + 1) % INPUT_EVENTS
                }
                buf.putInt(INPUT_OFF, head)
                true
            }
            override fun commitText(text: CharSequence?, newCursorPosition: Int) =
                send(20, (text ?: "").toString().codePoints().toArray() + -1, newCursorPosition)
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int) =
                send(24, (text ?: "").toString().codePoints().toArray() + -1, newCursorPosition)
            override fun finishComposingText() = send(25, intArrayOf(0))
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) =
                send(21, intArrayOf(beforeLength), afterLength)
            override fun performEditorAction(actionCode: Int) = send(22, intArrayOf(actionCode))
            override fun sendKeyEvent(event: android.view.KeyEvent) = send(23, intArrayOf(event.keyCode), event.action)
        }
    }

    private fun enqueueTouch(type: Int, x: Float, y: Float, pressure: Float) {
        lastTouchX = x
        lastTouchY = y
        synchronized(lock) {
            touchDirty = true
            val buf = shared ?: return
            runCatching {
                val head = buf.getInt(INPUT_OFF)
                val tail = buf.getInt(INPUT_OFF + 4)
                val next = (head + 1) % INPUT_EVENTS
                if (next != tail) {
                    val off = INPUT_DATA + head * INPUT_EVENT_SIZE
                    buf.putInt(off, type)
                    buf.putInt(off + 4, x.toInt())
                    buf.putInt(off + 8, y.toInt())
                    buf.putInt(off + 12, (pressure * 65535f).toInt().coerceIn(0, 65535))
                    buf.putInt(INPUT_OFF, next)
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            val tr = toggleRect
            val hit = buttonRects.firstOrNull { it.second.contains(event.x, event.y) }?.first
                ?: if (tr != null && tr.contains(event.x, event.y)) "__TOGGLE" else null
            if (hit != null) {
                activeButton = hit
                synchronized(lock) { mirrorDirty = true }
                return true
            }
        }
        val ab = activeButton
        if (ab != null) {
            if (action == MotionEvent.ACTION_UP) {
                activeButton = null
                performToolbarAction(ab)
            } else if (action == MotionEvent.ACTION_CANCEL) {
                activeButton = null
            }
            return true
        }
        if (locked) {
            if (action == MotionEvent.ACTION_UP) {
                locked = false
                synchronized(lock) { mirrorDirty = true }
            }
            return true
        }
        if (!guestReady && !guestHalted) return true
        if (!desktopActive || !customDesktopEnabled) {
            val type = when (action) {
                MotionEvent.ACTION_DOWN -> 0
                MotionEvent.ACTION_MOVE -> 1
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 2
                else -> return true
            }
            enqueueTouch(type, event.x, event.y, event.pressure)
            return true
        }
        val openApp = openGsiApp
        if (openApp != null) {
            if (gsiStatusForwarding) {
                when (action) {
                    MotionEvent.ACTION_MOVE -> enqueueTouch(1, event.x, event.y, event.pressure)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        enqueueTouch(2, event.x, event.y, event.pressure)
                        gsiStatusForwarding = false
                    }
                }
                return true
            }
            if (gsiPressActive) {
                when (action) {
                    MotionEvent.ACTION_MOVE -> return true
                    MotionEvent.ACTION_UP -> {
                        val p = touchToMirror(event.x, event.y)
                        gsiPressActive = false
                        if (p != null && p.first in 40f..185f && p.second in 90f..240f) {
                            openGsiApp = null
                            synchronized(lock) {
                                desktopDirty = true
                                mirrorDirty = true
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        gsiPressActive = false
                        return true
                    }
                }
                return true
            }
            if (action == MotionEvent.ACTION_DOWN) {
                val p = touchToMirror(event.x, event.y)
                if (p != null && p.second >= 84f) {
                    gsiPressActive = true
                    gsiDownMirrorX = p.first
                    gsiDownMirrorY = p.second
                    return true
                }
                // Top status-bar strip: forward to the probe so the AOSP shade can open.
                gsiStatusForwarding = true
                enqueueTouch(0, event.x, event.y, event.pressure)
                return true
            }
            return true
        }

        // Desktop (no GSI app open)
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val p = touchToMirror(event.x, event.y)
                val hit = p?.let { findDesktopHit(it.first, it.second) }
                desktopDownHit = hit
                desktopDownX = event.x
                desktopDownY = event.y
                desktopPressActive = hit != null
                desktopSwipeFromIcon = hit != null
                desktopSwipeTracking = true
                desktopSwipeHorizontal = false
                desktopSwipeMoved = false
                desktopSwipeOffset = 0f
                desktopSwipeStartX = p?.first ?: 0f
                desktopSwipeStartY = p?.second ?: 0f
                desktopSwipeLastX = 0f
                pendingForward = false
                pendingForwarded = false
                pendingDownX = event.x
                pendingDownY = event.y
                pendingDownPressure = event.pressure
                if (hit != null) return true
                // Touches in the status-bar strip go straight to SystemUI.
                if (p != null && p.second < 84f) {
                    pendingForward = true
                    pendingForwarded = true
                    enqueueTouch(0, event.x, event.y, event.pressure)
                } else {
                    pendingForward = true
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!desktopSwipeTracking) return true
                updateDesktopSwipe(event)
                if (desktopSwipeHorizontal) {
                    if (pendingForward && pendingForwarded) {
                        // Cancel the probe gesture at its original down coordinates.
                        enqueueTouch(2, pendingDownX, pendingDownY, pendingDownPressure)
                        pendingForwarded = false
                    }
                    return true
                }
                if (pendingForward) {
                    if (pendingForwarded) {
                        enqueueTouch(1, event.x, event.y, event.pressure)
                    } else {
                        val p = touchToMirror(event.x, event.y)
                        val dy = (p?.second ?: desktopSwipeStartY) - desktopSwipeStartY
                        if (kotlin.math.abs(dy) > 18f) {
                            enqueueTouch(0, pendingDownX, pendingDownY, pendingDownPressure)
                            enqueueTouch(1, event.x, event.y, event.pressure)
                            pendingForwarded = true
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!desktopSwipeTracking) return true
                updateDesktopSwipe(event)
                val wasHorizontal = desktopSwipeHorizontal
                val moved = desktopSwipeMoved
                val fromIcon = desktopSwipeFromIcon
                val hit = desktopDownHit
                val wasForwarded = pendingForwarded
                val dx = event.x - desktopDownX
                val dy = event.y - desktopDownY
                if (wasHorizontal) {
                    finishDesktopSwipe(commit = true)
                    if (wasForwarded) enqueueTouch(2, pendingDownX, pendingDownY, pendingDownPressure)
                } else {
                    finishDesktopSwipe(commit = false)
                    if (fromIcon) {
                        if (hit != null && !moved && dx * dx + dy * dy <= 48f * 48f) {
                            val p = touchToMirror(event.x, event.y)
                            if (p != null && findDesktopHit(p.first, p.second)?.app == hit.app) {
                                openGsiApp = hit.app
                                synchronized(lock) {
                                    desktopDirty = true
                                    mirrorDirty = true
                                }
                            }
                        }
                    } else if (wasForwarded) {
                        enqueueTouch(2, event.x, event.y, event.pressure)
                    }
                }
                pendingForward = false
                pendingForwarded = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!desktopSwipeTracking) return true
                val wasForwarded = pendingForwarded
                val fromIcon = desktopSwipeFromIcon
                finishDesktopSwipe(commit = false)
                if (wasForwarded && !fromIcon) enqueueTouch(2, pendingDownX, pendingDownY, pendingDownPressure)
                pendingForward = false
                pendingForwarded = false
                return true
            }
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && desktopActive && openGsiApp != null) {
            openGsiApp = null
            synchronized(lock) {
                desktopDirty = true
                mirrorDirty = true
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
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
        const val MIRROR_DESKTOP_OFF = 0x1000F0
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
