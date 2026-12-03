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
    }
}
