package com.response.capture

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 响应器本地日志：只存本机，不联网上传。 */
object CaptureLog {
    private const val PREFS = "response_capture"
    private const val KEY_LOG = "log"
    private const val KEY_LISTENING = "listening"
    private const val MAX_LOG_CHARS = 20000

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isListening(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LISTENING, true)

    fun setListening(context: Context, listening: Boolean) {
        prefs(context).edit().putBoolean(KEY_LISTENING, listening).apply()
    }

    fun append(context: Context, line: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val old = prefs(context).getString(KEY_LOG, "") ?: ""
        val next = ("[$time] $line\n" + old).take(MAX_LOG_CHARS)
        prefs(context).edit().putString(KEY_LOG, next).apply()
    }

    fun log(context: Context): String = prefs(context).getString(KEY_LOG, "") ?: ""

    fun clear(context: Context) {
        prefs(context).edit().putString(KEY_LOG, "").apply()
    }
}
