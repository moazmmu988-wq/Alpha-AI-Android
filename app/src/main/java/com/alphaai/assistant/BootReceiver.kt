package com.alphaai.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts background listening after a reboot if the user left it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED &&
            Prefs(context).backgroundListening
        ) {
            AssistantService.start(context)
        }
    }
}
