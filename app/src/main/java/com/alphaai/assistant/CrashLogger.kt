package com.alphaai.assistant

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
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

    @Volatile
    private var installed = false

    @Volatile
    private var dispatchStart = 0L
    @Volatile
    private var dispatchWhat: String? = null

    fun init(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        if (installed) return
        installed = true
        runCatching {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler(RecoveringHandler(previous, app))
        }
        installSlowMessageWatch()
    }

    /**
     * Keeps the app alive when the UI thread throws.
     *
     * An exception on the UI thread normally ends the process. Everything that
     * runs there is already wrapped, so reaching this handler means something
     * slipped through: the trace is written to a file, the user is told, the
     * main screen comes back and the looper restarts. Three failures inside a
     * minute means recovery is not working, and the process is allowed to die
     * so the system can start it clean.
     */
    private class RecoveringHandler(
        private val previous: Thread.UncaughtExceptionHandler?,
        private val context: Context
    ) : Thread.UncaughtExceptionHandler {

        override fun uncaughtException(thread: Thread, error: Throwable) {
            runCatching { saveCrash(context, thread, error) }
            runCatching { SafeMode.noteCrash(context) }
            val onUi = runCatching { thread === Looper.getMainLooper()?.thread }
                .getOrDefault(false)
            if (onUi && allowRecovery()) {
                runCatching {
                    AppLog.add("crash", "recovered on UI: ${error.javaClass.simpleName}")
                }
                if (recoverUi(context)) return
            }
            previous?.uncaughtException(thread, error)
        }

        private fun allowRecovery(): Boolean = runCatching {
            synchronized(this) {
                val now = System.currentTimeMillis()
                if (now - windowStart > 60_000L) {
                    windowStart = now
                    crashCount = 0
                }
                crashCount++
                crashCount <= 3
            }
        }.getOrDefault(false)

        /** True when the looper is running again. */
        private fun recoverUi(context: Context): Boolean {
            val main = runCatching { Looper.getMainLooper() }.getOrNull() ?: return false
            runCatching {
                Handler(main).post {
                    runCatching {
                        Toast.makeText(
                            context,
                            "حصل خطأ بسيط، رجعتك للشاشة الرئيسية 🙏",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    runCatching {
                        context.startActivity(
                            Intent(context, MainActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                            )
                        )
                    }
                }
            }
            // The UI thread left Looper.loop() when the exception was thrown,
            // so enter it again: the queued "go back to the main screen" runs
            // and the app stays usable.
            while (allowRecovery()) {
                try {
                    Looper.loop()
                    return true
                } catch (t: Throwable) {
                    runCatching { saveCrash(context, Thread.currentThread(), t) }
                    runCatching {
                        AppLog.add("crash", "repeated: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            }
            runCatching { AppLog.add("crash", "giving up after repeated crashes") }
            return false
        }

        private companion object {
            /** Crashes inside the current window, used to stop a recovery loop. */
            var crashCount = 0
            var windowStart = 0L
        }
    }

    /** Writes the full report for [error]; never throws. */
    internal fun saveCrash(context: Context, thread: Thread, error: Throwable) {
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
                append("\n--- last app log lines ---\n")
                append(AppLog.dump()).append('\n')
                append("--- end of log ---\n")
                append("Thread: ").append(thread.name).append('\n')
                append('\n')
                append(Log.getStackTraceString(error))
            }
            File(context.filesDir, CRASH_FILE).writeText(scrub(text))
        }
    }

    /** Removes anything that looks like a credential before it is shared. */
    internal fun scrub(text: String): String = text
        .replace(Regex("sk-[A-Za-z0-9_\\-]{8,}"), "sk-***")
        .replace(Regex("AQ\\.[A-Za-z0-9_\\-]{8,}"), "AQ.***")
        .replace(Regex("AIza[A-Za-z0-9_\\-]{10,}"), "AIza***")
        .replace(Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]{8,}"), "Bearer ***")
        .replace(Regex("(?i)(api[_-]?key=)[^&\\s\"]+"), "$1***")

    /**
     * Last-resort diagnostics for the UI thread: any single message that keeps
     * it busy for over 1.5s is written to the log, so a frozen screen can be
     * traced to the work that blocked it even when nothing throws.
     */
    private fun installSlowMessageWatch() {
        runCatching {
            val main = Looper.getMainLooper() ?: return
            main.setMessageLogging { line ->
                runCatching {
                    if (line == null) return@runCatching
                    val now = SystemClock.uptimeMillis()
                    if (line.startsWith(">>>>> Dispatching")) {
                        dispatchStart = now
                        dispatchWhat = line
                    } else if (line.startsWith("<<<<< Finished")) {
                        val took = now - dispatchStart
                        if (took > 1_500L) {
                            AppLog.add("ui", "main thread busy ${took}ms: ${dispatchWhat?.takeLast(70)}")
                        }
                    }
                }
            }
        }
    }

    internal fun appVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    // ---------- breadcrumbs (native-crash detection) ----------

    /** Breadcrumb for callers that have no Context; uses the app context. */
    fun breadcrumb(action: String) {
        appContext?.let { breadcrumb(it, action) }
    }

    fun breadcrumb(context: Context, action: String) {
        runCatching {
            File(context.filesDir, BREADCRUMB_FILE)
                .writeText("${Date()} - $action")
        }
    }

    fun clearBreadcrumb(context: Context) {
        runCatching { File(context.filesDir, BREADCRUMB_FILE).delete() }
    }

    /** Clears the breadcrumb for callers without a Context. */
    fun clearBreadcrumb() {
        appContext?.let { clearBreadcrumb(it) }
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
            // The line the user reads on screen: the last step that never
            // reported back is the step that killed the process.
            append("آخر خطوة قبل الإغلاق: ").append(breadcrumb).append("\n")
            exitReason(context)?.let { append("Android says: ").append(it).append('\n') }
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

    /**
     * The diagnostics as a real file, so "share" sends everything.
     *
     * A crash report when the last run ended badly; otherwise the current app
     * log, which is what a wrong reply (a rejected request, a failed action)
     * leaves behind. Either way there is a file to send: without this, a bug
     * that does not crash produced nothing the user could hand over.
     */
    /**
     * How Android says the last process ended.
     *
     * Android 11+ keeps the exit reason of the last runs, including a native
     * crash and an ANR, with the signal number. A SIGSEGV cannot be caught
     * from Kotlin, so this is the closest thing to a native tombstone: the
     * system records it and we read it on the next start.
     */
    fun exitReason(context: Context): String? {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) null else {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                    as? android.app.ActivityManager
                val reasons = am?.getHistoricalProcessExitReasons(context.packageName, 0, 3)
                    ?: return null
                val last = reasons.firstOrNull { it.reason != 1 } ?: return null
                val label = when (last.reason) {
                    2 -> "killed by signal ${last.status}"
                    3 -> "killed for low memory"
                    4 -> "Java crash"
                    5 -> "native crash (SIGSEGV or abort inside native code)"
                    6 -> "ANR - the app stopped responding"
                    7 -> "initialization failure"
                    9 -> "excessive resource use"
                    10, 11 -> "closed by the user or the system"
                    else -> "reason code ${last.reason}"
                }
                val at = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(java.util.Date(last.timestamp))
                val desc = last.description?.replace("\n", " ")?.take(200)
                "$label at $at" + if (desc.isNullOrBlank()) "" else " ($desc)"
            }
        } catch (t: Throwable) {
            null
        }
    }

    fun reportFile(context: Context): File? {
        val report = pendingReport(context)
            ?: "مفيش كراش مسجل في الفتحة دي.\nNo crash was recorded in this run.\n"
        return runCatching {
            val dir = File(context.cacheDir, "logs").apply { mkdirs() }
            val file = File(dir, "alpha-ai-crash.txt")
            file.writeText(
                report + "\n\n--- full app log ---\n" + AppLog.dump() +
                    "\n--- end of log ---\n"
            )
            file
        }.getOrNull()
    }

    fun clearReports(context: Context) {
        runCatching { File(context.filesDir, CRASH_FILE).delete() }
        clearBreadcrumb(context)
    }
}
