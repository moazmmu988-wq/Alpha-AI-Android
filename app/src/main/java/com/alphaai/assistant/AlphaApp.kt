package com.alphaai.assistant

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.StrictMode

/**
 * Application entry point.
 *
 * Order matters: the crash handler and the log are installed before anything
 * else touches disk or preferences, so a failure in the first screen is still
 * captured. Nothing in here is allowed to throw: the app must always open.
 */
class AlphaApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 1. Crash capture + log buffer, before any other work.
        runCatching { CrashLogger.init(this) }
        runCatching { SafeMode.onStart(this) }
        AppLog.add("app", "onCreate")

        // 2. Debug builds only: flag any disk, network or slow call made on the
        // UI thread instead of letting it become a freeze on a slow phone.
        installStrictMode()

        // 3. Theme from Settings (applies before any screen is drawn).
        runCatching {
            androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                when (Prefs(this).themeMode) {
                    "dark" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                    "light" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                    else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }.onFailure { AppLog.add("app", "theme read failed: ${it.javaClass.simpleName}") }

        AppLog.add("app", "ready")
    }

    private fun installStrictMode() {
        val debuggable = runCatching {
            (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        }.getOrDefault(false)
        if (!debuggable) return
        runCatching {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .detectCustomSlowCalls()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build()
            )
        }
    }
}
