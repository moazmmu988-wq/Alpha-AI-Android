package com.alphaai.assistant

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small in-app log ring buffer.
 *
 * Android does not let an app read its own logcat on modern versions, so the
 * only way to know what happened before a crash is to keep our own lines.
 * Every request, model choice, HTTP status, tool call and screen transition
 * writes one line here; the crash report carries the last [MAX] of them.
 *
 * Secrets are scrubbed on the way in, never on the way out.
 */
object AppLog {

    private const val MAX = 300

    private val lines = ArrayDeque<String>()

    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        val line = "${stamp.format(Date())} [$tag] ${scrub(message)}"
        lines.addLast(line)
        while (lines.size > MAX) lines.removeFirst()
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() = lines.clear()

    /** A key must never reach a file that can be shared. */
    private fun scrub(text: String): String = text
        .replace(Regex("sk-[A-Za-z0-9_\\-]{8,}"), "sk-***")
        .replace(Regex("AQ\\.[A-Za-z0-9_\\-]{8,}"), "AQ.***")
        .replace(Regex("AIza[A-Za-z0-9_\\-]{8,}"), "AIza***")
        .replace(Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]{8,}"), "Bearer ***")
        .replace(Regex("(?i)(api[_-]?key[\"=:\\s]+)[^&\\s\"]+"), "$1***")
}
