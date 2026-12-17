package dev.silver.shell

import android.content.Context
import org.json.JSONArray

/** Small persistent recent-command list for the Silver shell input box. */
object CommandHistory {
    private const val PREFS = "silver_ui"
    private const val KEY = "recent_commands"
    private const val MAX = 12

    fun load(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            List(array.length()) { index -> array.optString(index) }
                .filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun remember(context: Context, command: String): List<String> {
        val clean = command.trim()
        if (clean.isEmpty()) return load(context)
        val next = (listOf(clean) + load(context).filterNot { it == clean }).take(MAX)
        val array = JSONArray()
        next.forEach { array.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, array.toString())
            .apply()
        return next
    }
}
