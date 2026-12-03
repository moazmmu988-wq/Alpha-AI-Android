package com.alphaai.assistant

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.util.Date

/**
 * Crash-safe diagnostics.
 *
 * Two layers:
 * 1. A default uncaught-exception handler that saves the full Java crash
 *    (device, Android version, stack trace, last action) to a file, then
 *    hands off to the system handler. On the next launch the user gets a
 *    report they can copy or share.
 * 2. Breadcrumbs: before risky native operations (model load, inference)
 *    we write a small "last action" file. A native crash kills the process
 *    without a Java exception, so on the next launch a leftover breadcrumb
 *    tells us exactly what the app was doing when it died - and the model
 *    that killed it gets blocked automatically so it cannot crash again.
 */
object CrashLogger {

    private const val CRASH_FILE = "last_crash.txt"
    private const val BREADCRUMB_FILE = "last_action.txt"
    private const val BLOCKED_FILE = "blocked_models.txt"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current is AlphaHandler) return
        Thread.setDefaultUncaughtExceptionHandler(
            AlphaHandler(current, context.applicationContext)
        )
    }

    private class AlphaHandler(
        private val previous: Thread.UncaughtExceptionHandler?,
        private val context: Context
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            runCatching {
                val text = buildString {
                    append("Alpha AI crash report\n")
                    append("Time: ").append(Date().toString()).append('\n')
                    append("Device: ").append(Build.MANUFACTURER)
                        .append(' ').append(Build.MODEL).append('\n')
                    append("Android: ").append(Build.VERSION.RELEASE)
                        .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
                    append("App version: ").append(appVersion(context)).append('\n')
                    append("Last action: ")
                        .append(rawBreadcrumb(context) ?: "-").append('\n')
                    append("Thread: ").append(thread.name).append('\n')
                    append('\n')
                    append(Log.getStackTraceString(error))
                }
                // Never let a key end up in a log file that can be shared
                val scrubbed = text
                    .replace(Regex("sk-[A-Za-z0-9_\\-]{8,}"), "sk-***")
                    .replace(Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]{8,}"), "Bearer ***")
                    .replace(Regex("(?i)(api[_-]?key=)[^&\\s\"]+"), "$1***")
                File(context.filesDir, CRASH_FILE).writeText(scrubbed)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun appVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    // ---------- breadcrumbs (native-crash detection) ----------

    fun breadcrumb(context: Context, action: String) {
        runCatching {
            File(context.filesDir, BREADCRUMB_FILE)
                .writeText("${Date()} - $action")
        }
    }

    fun clearBreadcrumb(context: Context) {
        runCatching { File(context.filesDir, BREADCRUMB_FILE).delete() }
    }

    fun rawBreadcrumb(context: Context): String? = runCatching {
        val f = File(context.filesDir, BREADCRUMB_FILE)
        if (f.exists()) f.readText().trim().ifBlank { null } else null
    }.getOrNull()

    /**
     * True when the leftover breadcrumb was written before a RISKY native
     * operation (model load/inference). Download breadcrumbs are excluded:
     * swiping the app away mid-download is normal and must not block models.
     */
    fun breadcrumbIsNativeRisk(context: Context): Boolean {
        val text = rawBreadcrumb(context) ?: return false
        return text.contains("loading model") || text.contains("running inference") ||
            text.contains("warmup")
    }

    /** Model id (m0..m3) mentioned in the breadcrumb, if any. */
    fun breadcrumbModelId(context: Context): String? {
        val text = rawBreadcrumb(context) ?: return null
        return Regex("\\b(m[0-3])\\b").find(text)?.groupValues?.get(1)
    }

    // ---------- blocked models (survive reinstall-free restarts) ----------

    fun blockModel(context: Context, modelId: String, reason: String) {
        runCatching {
            File(context.filesDir, BLOCKED_FILE)
                .appendText("$modelId | ${Date()} | $reason\n")
        }
    }

    fun blockedModels(context: Context): Set<String> = runCatching {
        val f = File(context.filesDir, BLOCKED_FILE)
        if (!f.exists()) emptySet()
        else f.readLines().mapNotNull { it.split('|').firstOrNull()?.trim() }
            .filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    fun unblockAll(context: Context) {
        runCatching { File(context.filesDir, BLOCKED_FILE).delete() }
    }

    // ---------- pending report for the next launch ----------

    /**
     * Returns a human-readable report if the previous run ended badly:
     * either a saved Java crash, or a leftover breadcrumb (native kill /
     * out-of-memory by the system). Null when the last run exited cleanly.
     */
    fun pendingReport(context: Context): String? {
        val crash = runCatching {
            val f = File(context.filesDir, CRASH_FILE)
            if (f.exists()) f.readText().trim().ifBlank { null } else null
        }.getOrNull()
        if (crash != null) return crash

        val breadcrumb = rawBreadcrumb(context) ?: return null
        val modelId = if (breadcrumbIsNativeRisk(context)) breadcrumbModelId(context) else null
        return buildString {
            append("The app was closed by the system during its last run ")
            append("(no Java crash - usually low memory or a native crash).\n\n")
            append("It was busy with: ").append(breadcrumb).append('\n')
            if (modelId != null) {
                append("\nModel ").append(modelId)
                    .append(" has been blocked automatically so it cannot ")
                    .append("crash the app again. Please use a smaller model ")
                    .append("from the Models tab.")
            }
            append("\n\nDevice: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL)
            append(", Android ").append(Build.VERSION.RELEASE)
            append(" (API ").append(Build.VERSION.SDK_INT).append(")")
            append(", app v").append(appVersion(context))
        }
    }

    fun clearReports(context: Context) {
        runCatching { File(context.filesDir, CRASH_FILE).delete() }
        clearBreadcrumb(context)
    }
}
