package com.alphaai.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.view.accessibility.AccessibilityManager
import android.graphics.Path
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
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

    /**
     * Waits briefly for the service to (re)connect.
     *
     * The system drops and rebinds the accessibility service on its own (a
     * restart, a permission toggle, memory pressure). An action that arrives
     * in that gap used to fail with "not enabled" while the service was in
     * fact on. This gives the binding a moment to come back before giving up.
     * Only call it off the UI thread: it sleeps.
     */
    fun awaitBound(timeoutMs: Long = 900L): Boolean {
        if (service != null) return true
        val onUi = runCatching { Looper.myLooper() == Looper.getMainLooper() }
            .getOrDefault(false)
        if (onUi) return false
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (service != null) return true
            runCatching { Thread.sleep(50L) }
        }
        return service != null
    }

    /** The connected service, waiting for a rebind when it is not there yet. */
    private fun bound(): AlphaAccessibilityService? {
        service?.let { return it }
        awaitBound()
        return service
    }

    /**
     * True when a device action can actually run: the service is bound, or the
     * system says it is enabled and will rebind. A hard crash makes Android
     * turn the service off, so this has to be asked every time, not once.
     */
    fun canAct(context: Context): Boolean = service != null || isEnabled(context)

    /**
     * True when this build actually declares the accessibility service, so the
     * system can list it. A build without the declaration cannot be fixed from
     * inside the app: the honest answer is to say so, not to send him to a
     * settings screen where the app does not exist.
     */
    fun isDeclared(context: Context): Boolean = runCatching {
        val intent = android.content.Intent("android.accessibilityservice.AccessibilityService")
        val list = context.packageManager.queryIntentServices(intent, 0)
        list.any { it.serviceInfo?.packageName == context.packageName }
    }.getOrDefault(false)

    /** Shown when the build itself has no service to enable. */
    const val MISSING_LINE_AR =
        "التحكم في التليفون مش متاح في النسخة دي من التطبيق (خدمة الوصول مش متسجلة). ابعتلي سجل الأخطاء من More وأنا أظبطها."

    /** The line shown when phone control is off, with the settings button. */
    const val OFF_LINE_AR =
        "خدمة الوصول مقفولة، التطبيق مش هيقدر ينفذ أوامر على التليفون. دوس هنا لتفعيلها"

    /** Opens the system accessibility list so he can switch the service on. */
    fun openSettings(context: Context) {
        runCatching {
            context.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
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
        bound()?.performGlobalAction(action) ?: false
    }.getOrDefault(false)

    /** Types [text] into the currently focused input field. */
    fun typeText(text: String): Boolean = runCatching { typeTextUnsafe(text) }.getOrDefault(false)

    private fun typeTextUnsafe(text: String): Boolean {
        val svc = bound() ?: return false
        // rootInActiveWindow is null on the lock screen and during transitions:
        // a null root is a normal answer, never a crash.
        val root = svc.rootInActiveWindow ?: return false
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
        val svc = bound() ?: return false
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
        val svc = bound() ?: return false
        val dm = svc.resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val startY = dm.heightPixels * (if (forward) 0.7f else 0.3f)
        val endY = dm.heightPixels * (if (forward) 0.3f else 0.7f)
        return swipe(cx, startY, cx, endY, 400)
    }
}
