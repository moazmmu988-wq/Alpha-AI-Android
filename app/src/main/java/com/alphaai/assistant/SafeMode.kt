package com.alphaai.assistant

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences

/**
 * Safe mode: what keeps a remaining crash recoverable instead of a loop.
 *
 * Two crashes inside a minute mean one of the heavy subsystems is the cause,
 * and a plain restart drops the user straight back into it. The next start
 * comes up with the bubble, background listening and the neural voice off,
 * and offers to turn them back on one at a time. Everything here is guarded:
 * a failure while handling a failure must not add a second crash.
 */
object SafeMode {

    private const val FILE = "alpha_safe_mode"
    private const val KEY_STRIKES = "strikes"
    private const val KEY_LAST = "last_crash"
    private const val KEY_ACTIVE = "active"
    private const val WINDOW_MS = 60_000L

    private fun store(context: Context): SharedPreferences? = runCatching {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }.getOrNull()

    /** Called from the crash handler, before the process is allowed to die. */
    fun noteCrash(context: Context) {
        runCatching {
            val p = store(context) ?: return
            val now = System.currentTimeMillis()
            val last = p.getLong(KEY_LAST, 0L)
            val strikes = if (now - last in 0..WINDOW_MS) p.getInt(KEY_STRIKES, 0) + 1 else 1
            p.edit().putInt(KEY_STRIKES, strikes).putLong(KEY_LAST, now).commit()
            AppLog.add("safe", "crash $strikes inside the window")
            if (strikes >= 2) activate(context)
        }
    }

    /** A start that comes up without a crash clears the streak. */
    fun onStart(context: Context) {
        runCatching {
            val p = store(context) ?: return
            val last = p.getLong(KEY_LAST, 0L)
            if (System.currentTimeMillis() - last > WINDOW_MS) {
                p.edit().putInt(KEY_STRIKES, 0).apply()
            }
        }
    }

    fun isActive(context: Context): Boolean =
        runCatching { store(context)?.getBoolean(KEY_ACTIVE, false) ?: false }.getOrDefault(false)

    /** Switches the risky subsystems off and remembers that it did. */
    private fun activate(context: Context) {
        runCatching {
            val prefs = Prefs(context)
            prefs.bubbleEnabled = false
            prefs.bubbleOnBoot = false
            prefs.backgroundListening = false
            prefs.neuralVoiceEnabled = false
            store(context)?.edit()?.putBoolean(KEY_ACTIVE, true)?.commit()
            AppLog.add("safe", "safe mode on: bubble, background voice, neural voice off")
            runCatching { BubbleService.stop(context) }
        }
    }

    fun clear(context: Context) {
        runCatching {
            store(context)?.edit()?.putBoolean(KEY_ACTIVE, false)?.putInt(KEY_STRIKES, 0)?.commit()
            AppLog.add("safe", "safe mode cleared")
        }
    }

    /** One Arabic line, and the three subsystems he can bring back one by one. */
    fun promptIfActive(activity: Activity) {
        if (!isActive(activity)) return
        runCatching {
            val prefs = Prefs(activity)
            val labels = arrayOf("الأيقونة العايمة", "الاستماع في الخلفية", "الصوت العصبي HD")
            val checked = booleanArrayOf(
                prefs.bubbleEnabled,
                prefs.backgroundListening,
                prefs.neuralVoiceEnabled
            )
            androidx.appcompat.app.AlertDialog.Builder(activity)
                .setTitle("وضع الأمان")
                .setMessage(
                    "التطبيق قفل مرتين ورا بعض، فقفلت المميزات التقيلة مؤقتًا. " +
                        "رجّع اللي تحبه واحدة واحدة."
                )
                .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                    runCatching {
                        when (which) {
                            0 -> {
                                prefs.bubbleEnabled = isChecked
                                prefs.bubbleOnBoot = isChecked
                            }
                            1 -> prefs.backgroundListening = isChecked
                            2 -> prefs.neuralVoiceEnabled = isChecked
                        }
                    }
                }
                .setPositiveButton("تمام") { d, _ ->
                    d.dismiss()
                    clear(activity)
                }
                .setNegativeButton("سيبها مقفولة") { d, _ -> d.dismiss() }
                .setCancelable(false)
                .show()
        }
    }
}
