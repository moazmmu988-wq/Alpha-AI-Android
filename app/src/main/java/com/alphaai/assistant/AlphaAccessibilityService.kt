package com.alphaai.assistant

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Gives Alpha AI real control of the phone: global actions (back, home,
 * recents, notifications, lock, screenshot), taps, swipes/scrolls and typing
 * into the focused field. Android requires the user to enable it once in
 * Settings > Accessibility; the app only bridges to it when connected.
 */
class AlphaAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLog.add("acc", "service connected")
        AccessibilityController.service = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We act on demand; no need to observe events.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        // The system drops the service on a hard kill or a permission change.
        // The next action waits for a rebind instead of assuming it is gone.
        AppLog.add("acc", "service unbound")
        AccessibilityController.service = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityController.service = null
        super.onDestroy()
    }
}
