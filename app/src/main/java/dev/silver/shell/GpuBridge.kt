package dev.silver.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.Parcelable
import android.view.View
import java.io.File
import java.lang.ref.WeakReference

/**
 * GPU-direct guest display bridge (host side).
 *
 * SurfaceFlinger keeps root layers of an unprivileged uid in an offscreen hierarchy, so the guest
 * window tree (built by the in-process guest WindowManagerService) never reaches the display. The
 * host app owns a real on-screen window: we create a container layer under our own window layer and
 * hand its SurfaceControl to the probe, which reparents its display root into it. From then on the
 * guest windows are regular on-screen layers composited by SurfaceFlinger on the GPU — no
 * PixelCopy / CPU mirror. The probe confirms with the `gpu-active` marker file.
 *
 * Transport: the probe broadcasts `GPU_REQUEST` with its reply binder (hidden Intent IBinder extra)
 * to this receiver; we reply on that binder with an Intent carrying the container SurfaceControl.
 */
object GpuBridge {
    const val ACTION_REQUEST = "dev.silver.shell.GPU_REQUEST"
    private const val LAYER_NAME = "silver-guest-root"

    @Volatile var enabled = false
    @Volatile private var activeView: View? = null
    private var container: Any? = null
    private var exempted = false
    private var hostView = WeakReference<View>(null)
    private var receiver: BroadcastReceiver? = null

    private fun scClass(): Class<*> = Class.forName("android.view.SurfaceControl")

    private fun exempt() {
        if (exempted) return
        exempted = true
        runCatching {
            val vr = Class.forName("dalvik.system.VMRuntime")
            val runtime = vr.getDeclaredMethod("getRuntime").invoke(null)
            vr.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java).invoke(runtime, arrayOf("L"))
        }
    }

    fun init(context: Context, view: View) {
        hostView = WeakReference(view)
        if (receiver != null) return
        val appCtx = context.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val cb = runCatching {
                    Intent::class.java.getDeclaredMethod("getIBinderExtra", String::class.java).invoke(intent, "cb") as? IBinder
                }.getOrNull()
                if (cb == null) { NativeRuntime.append("aosp: GPU-bridge request without binder"); return }
                val appThread = runCatching {
                    val atClass = Class.forName("android.app.ActivityThread")
                    val at = atClass.getMethod("currentActivityThread").invoke(null)
                    atClass.getDeclaredMethod("getApplicationThread").apply { isAccessible = true }
                        .invoke(at) as? android.os.IInterface
                }.getOrNull()?.asBinder()
                val v = hostView.get() ?: return
                val c = ensureContainer(v) ?: run { NativeRuntime.append("aosp: GPU-bridge host window layer not ready"); return }
                val ok = runCatching {
                    val stub = Class.forName("android.content.IIntentReceiver\$Stub")
                    val target = stub.getMethod("asInterface", IBinder::class.java).invoke(null, cb)
                    val reply = Intent("dev.silver.shell.GPU_REPLY").putExtra("sc", c as Parcelable)
                    if (appThread != null) Intent::class.java
                        .getDeclaredMethod("putExtra", String::class.java, IBinder::class.java)
                        .invoke(reply, "appThread", appThread)
                    target.javaClass.getMethod(
                        "performReceive", Intent::class.java, Int::class.javaPrimitiveType, String::class.java,
                        android.os.Bundle::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).invoke(target, reply, 0, null, null, false, false, 0)
                }
                ok.onFailure { NativeRuntime.append("aosp: GPU-bridge reply FAIL $it") }
            }
        }
        val filter = IntentFilter(ACTION_REQUEST)
        val flags = if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_EXPORTED else 0
        runCatching { appCtx.registerReceiver(r, filter, flags) }
            .onFailure { NativeRuntime.append("aosp: GPU-bridge receiver register FAIL $it") }
        receiver = r
    }

    /**
     * Called when a host view gets a live surface (window becomes visible). The probe is asked to
     * drop its old container and re-request one, so the guest tree follows the visible window
     * (guest window <-> control window PiP preview).
     */
    fun activate(view: View) {
        val ctx = view.context.applicationContext
        init(ctx, view)
        if (activeView === view && container != null && windowLayer != null) return
        activeView = view
        hostView = WeakReference(view)
        container = null
        windowLayer = null
        runCatching {
            val sfs = File(ctx.filesDir, "root/sfs").apply { mkdirs() }
            File(sfs, "gpu-reset").writeText("${System.currentTimeMillis()}\n")
        }
    }

    fun isActive(view: View): Boolean = activeView === view

    /** Called when the host view becomes hidden; the next visible view will call activate(). */
    fun deactivate(view: View) {
        if (activeView === view) activeView = null
        if (hostView.get() === view) {
            hostView = WeakReference(null)
            container = null
            windowLayer = null
        }
    }

    private fun windowSurfaceControl(view: View): Any? {
        val root = view.rootView ?: return null
        val vri = runCatching {
            View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }.invoke(root)
        }.getOrNull() ?: return null
        val f = vri.javaClass.getDeclaredField("mSurfaceControl")
        f.isAccessible = true
        val sc = f.get(vri) ?: return null
        if (sc.javaClass.name != "android.view.SurfaceControl") return null
        return sc
    }

    /** Creates (once per window layer) the container layer under the host window and returns it. */
    private fun ensureContainer(view: View): Any? {
        val win = windowSurfaceControl(view) ?: return null
        if (container != null && win === windowLayer) return container
        exempt()
        val sc = scClass()
        val builder = sc.classLoader.loadClass("android.view.SurfaceControl\$Builder").getConstructor().newInstance()
        sc.classLoader.loadClass("android.view.SurfaceControl\$Builder").getMethod("setParent", sc).invoke(builder, win)
        sc.classLoader.loadClass("android.view.SurfaceControl\$Builder").getMethod("setName", String::class.java).invoke(builder, LAYER_NAME)
        sc.classLoader.loadClass("android.view.SurfaceControl\$Builder").getMethod("setContainerLayer").invoke(builder)
        sc.classLoader.loadClass("android.view.SurfaceControl\$Builder").getMethod("setHidden", java.lang.Boolean.TYPE).invoke(builder, false)
        val c = sc.classLoader.loadClass("android.view.SurfaceControl\$Builder").getMethod("build").invoke(builder)
        val txCls = sc.classLoader.loadClass("android.view.SurfaceControl\$Transaction")
        val tx = txCls.getConstructor().newInstance()
        // Window children: base guest SurfaceView (sub-layer -2) < guest tree (-1) < window buffer (0) < overlay (on top).
        txCls.getMethod("setLayer", sc, Int::class.javaPrimitiveType).invoke(tx, c, -1)
        txCls.getMethod("setPosition", sc, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType).invoke(tx, c, 0f, 0f)
        txCls.getMethod("show", sc).invoke(tx, c)
        txCls.getMethod("apply").invoke(tx)
        runCatching { txCls.getMethod("close").invoke(tx) }
        container = c
        windowLayer = win
        NativeRuntime.append("aosp: GPU-bridge container layer created under host window")
        return c
    }

    private var windowLayer: Any? = null
}
