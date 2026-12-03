package com.alphaai.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.view.accessibility.AccessibilityManager
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Bridge to [AlphaAccessibilityService]. All phone-control calls check
 * [isEnabled] first: Android requires the user to enable the service
 * manually in system Settings > Accessibility.
 */
object AccessibilityController {

    @Volatile
    var service: AlphaAccessibilityService? = null

    /** True only when the service is connected and we can dispatch to it. */
    fun isBound(): Boolean = service != null

    /**
     * True when the service is enabled in the system settings, even if this
     * process has not been bound to it yet. Checking the binding alone used to
     * report "not enabled" right after the app restarted, so phone control
     * looked broken while it was actually on.
     */
    fun isEnabled(context: Context): Boolean {
        if (service != null) return true
        return runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            val expected = ComponentName(context, AlphaAccessibilityService::class.java)
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any {
                    val si = it.resolveInfo?.serviceInfo ?: return@any false
                    si.packageName == expected.packageName && si.name == expected.className
                }
        }.getOrDefault(false)
    }

    fun back(): Boolean = global(AccessibilityService.GLOBAL_ACTION_BACK)
    fun home(): Boolean = global(AccessibilityService.GLOBAL_ACTION_HOME)
    fun recents(): Boolean = global(AccessibilityService.GLOBAL_ACTION_RECENTS)
    fun notifications(): Boolean = global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
    fun quickSettings(): Boolean = global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
    fun powerDialog(): Boolean = global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
    fun lockScreen(): Boolean = global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
    fun takeScreenshot(): Boolean = global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)

    /**
     * Every dispatch goes through here and can never throw: a service that was
     * revoked mid-session throws from inside the framework, which used to take
     * the whole app down.
     */
    private fun global(action: Int): Boolean = runCatching {
        service?.performGlobalAction(action) ?: false
    }.getOrDefault(false)

    /** Types [text] into the currently focused input field. */
    fun typeText(text: String): Boolean = runCatching { typeTextUnsafe(text) }.getOrDefault(false)

    private fun typeTextUnsafe(text: String): Boolean {
        val root = service?.rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun tap(x: Float, y: Float): Boolean = swipe(x, y, x, y, 80)

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean =
        runCatching { swipeUnsafe(x1, y1, x2, y2, durationMs) }.getOrDefault(false)

    private fun swipeUnsafe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val svc = service ?: return false
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return svc.dispatchGesture(gesture, null, null)
    }

    fun scroll(forward: Boolean): Boolean = runCatching { scrollUnsafe(forward) }.getOrDefault(false)

    private fun scrollUnsafe(forward: Boolean): Boolean {
        val svc = service ?: return false
        val dm = svc.resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val startY = dm.heightPixels * (if (forward) 0.7f else 0.3f)
        val endY = dm.heightPixels * (if (forward) 0.3f else 0.7f)
        return swipe(cx, startY, cx, endY, 400)
    }
}
