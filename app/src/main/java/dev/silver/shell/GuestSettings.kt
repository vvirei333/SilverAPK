package dev.silver.shell

import android.content.Context
import android.provider.Settings
import java.io.File

/**
 * Control-window settings that the host pushes to the in-process AOSP guest.
 * Written to files/root/sfs/guest-settings.txt and read by SystemServerProbe.
 */
object GuestSettings {
    private const val PREFS = "guest_settings"
    private const val KEY_BLUETOOTH = "bluetooth"
    private const val KEY_RAM = "ram_mb"
    private const val KEY_INTERNET = "internet_allowed"

    fun sfs(context: Context): File = File(context.filesDir, "root/sfs").apply { mkdirs() }

    fun internetAllowed(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_INTERNET, false)

    fun bluetooth(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BLUETOOTH, true)

    fun ramMb(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_RAM, 0)

    fun setBluetooth(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_BLUETOOTH, value).apply()
        write(context)
    }

    fun setRamMb(context: Context, value: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_RAM, value).apply()
        write(context)
    }

    /**
     * Host global restricted_networking_mode: 1 = blocked (default), 0 = guest sockets allowed.
     * The key is @hide so an app cannot read it (SecurityException); the intended state is kept
     * in SharedPreferences and the write result is verified via Settings.Global.putInt().
     */
    fun setHostInternetAllowed(context: Context, allowed: Boolean): Boolean {
        val result = try {
            Settings.Global.putInt(
                context.contentResolver,
                "restricted_networking_mode",
                if (allowed) 0 else 1,
            )
        } catch (t: Throwable) {
            false
        }
        if (result) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_INTERNET, allowed).apply()
            write(context)
        }
        return result
    }

    fun write(context: Context) {
        val allowed = internetAllowed(context)
        val txt = buildString {
            if (allowed) append("internet=1\n")
            append("bluetooth=").append(if (bluetooth(context)) "1" else "0").append('\n')
            append("ram_mb=").append(ramMb(context)).append('\n')
        }
        runCatching {
            val dir = sfs(context)
            val tmp = File(dir, "guest-settings.txt.tmp")
            tmp.writeText(txt)
            tmp.renameTo(File(dir, "guest-settings.txt"))
        }
    }

    /** Queue a guest console command (polled by SystemServerProbe every 150 ms). */
    fun sendGuestCommand(context: Context, command: String, arg: String = "") {
        val cleanCmd = command.trim()
        if (cleanCmd.isEmpty()) return
        runCatching {
            val f = File(sfs(context), "guest-cmd")
            f.writeText("${System.currentTimeMillis()}|$cleanCmd|${arg.trim()}")
        }
    }
}
