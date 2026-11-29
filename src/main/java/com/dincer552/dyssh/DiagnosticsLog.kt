package com.dincer552.dyssh

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiagnosticsLog {
    private const val PREFS = "dyssh_diagnostics"
    private const val KEY_EVENTS = "events"
    private const val MAX_EVENTS = 600

    @Synchronized
    fun record(context: Context, stage: String, message: String, level: String = "INFO", error: Throwable? = null) {
        val safeMessage = redact(message)
        val item = JSONObject()
            .put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date()))
            .put("level", level)
            .put("event", stage.take(100))
            .put("message", safeMessage.take(3000))
        if (error != null) {
            item.put("exception", error.javaClass.name)
            item.put("stackTrace", Log.getStackTraceString(error).let(::redact).take(8000))
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = runCatching { JSONArray(prefs.getString(KEY_EVENTS, "[]")) }.getOrDefault(JSONArray())
        val next = JSONArray()
        for (i in (old.length() - MAX_EVENTS + 1).coerceAtLeast(0) until old.length()) {
            runCatching { next.put(old.getJSONObject(i)) }
        }
        next.put(item)
        prefs.edit().putString(KEY_EVENTS, next.toString()).apply()
        if (level == "ERROR" || level == "FATAL") Log.e("DYSSH-Diagnostics", "$stage: $safeMessage", error)
        else Log.i("DYSSH-Diagnostics", "$stage: $safeMessage")
    }

    @Synchronized
    fun exportJson(context: Context): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        val events = runCatching {
            JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EVENTS, "[]"))
        }.getOrDefault(JSONArray())
        return JSONObject()
            .put("schema", "dyssh-diagnostics-v1")
            .put("exportedAt", System.currentTimeMillis())
            .put("app", JSONObject().put("packageName", context.packageName)
                .put("versionName", info.versionName ?: "unknown").put("versionCode", versionCode))
            .put("android", JSONObject().put("release", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT))
            .put("device", JSONObject().put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL))
            .put("events", events)
            .toString(2)
    }

    private fun redact(value: String): String {
        var text = value
        text = text.replace(Regex("(?i)(password|passwd|token|authorization|private[_-]?key|secret)(\\s*[=:]\\s*)[^\\s,;]+")) {
            "${it.groupValues[1]}${it.groupValues[2]}<redacted>"
        }
        text = text.replace(Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+"), "Bearer <redacted>")
        return text
    }
}
