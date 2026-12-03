package com.alphaai.assistant

import android.app.Application

/**
 * Application entry point: installs the crash logger before anything else
 * runs, so every crash from the very first frame is captured.
 */
class AlphaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLogger.init(this)
        // Theme from Settings (applies before any screen is drawn)
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            when (Prefs(this).themeMode) {
                "dark" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                "light" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }
}
