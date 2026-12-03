package com.alphaai.assistant

import android.content.Context

/**
 * "ارجع" as an intent, not a key press.
 *
 * A blind back in a messaging app either does nothing (the app swallowed it)
 * or closes the app from its root, and pressing twice is how the assistant
 * used to drop him out to the launcher. So each call reads the screen first,
 * takes exactly one step, and then reads again to prove the step landed.
 *
 * Order of preference: the app's own up/back affordance when the tree exposes
 * one, then the platform back once, then the up affordance again. If the
 * screen is identical after all of that, we are at the app's start and say so
 * instead of pressing back a second time.
 */
object SmartBack {

    private const val SETTLE_MS = 400L
    private const val SIGNATURE_CHARS = 400

    private val UP_LABELS = listOf(
        "رجوع", "أعلى", "اعلى", "Navigate up", "Back", "Close", "إغلاق", "اغلاق"
    )

    /** One step back, with a plain Arabic line about what happened. */
    fun exit(context: Context, ar: Boolean): String {
        if (!AccessibilityController.canAct(context)) {
            return if (ar) "خدمة الوصول مقفولة، مش هقدر أتحرك جوه التطبيق."
            else "Accessibility is off, so I can't move inside the app."
        }
        val before = signature()
        if (before.isBlank()) {
            return if (ar) "مش قادر أقرا الشاشة عشان أعرف أنا فين."
            else "I can't read the screen, so I don't know where we are."
        }

        // 1. The app's own affordance: inside a chat this is the header arrow.
        if (tapUp() && changed(before)) return done(ar)

        // 2. The platform back, once.
        runCatching { AccessibilityController.back() }
        Thread.sleep(SETTLE_MS)
        if (changed(before)) return done(ar)

        // 3. It did not move: try the header arrow once more, then stop.
        if (tapUp()) {
            Thread.sleep(SETTLE_MS)
            if (changed(before)) return done(ar)
        }
        AppLog.add("back", "no movement, treated as app root")
        return if (ar) "إحنا في أول التطبيق خلاص، مفيش خطوة ورا."
        else "We're already at the start of the app."
    }

    /** True when the visible screen changed enough to count as a new screen. */
    private fun changed(before: String): Boolean = signature() != before

    private fun signature(): String = runCatching {
        ScreenReader.snapshot(Int.MAX_VALUE).take(SIGNATURE_CHARS)
    }.getOrDefault("")

    /** Clicks the first up/back affordance the tree actually exposes. */
    private fun tapUp(): Boolean {
        for (label in UP_LABELS) {
            val out = runCatching { ScreenReader.tap(label) }.getOrDefault("")
            if (out.startsWith("دوست")) return true
        }
        return false
    }

    private fun done(ar: Boolean): String =
        if (ar) "رجعت خطوة واحدة." else "Went back one step."
}
