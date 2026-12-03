package com.alphaai.assistant

import android.Manifest
import android.provider.AlarmClock
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline command engine. Recognizes English and Egyptian Arabic voice/text
 * commands and runs them with plain Android intents (no extra APIs needed).
 * If a command needs a runtime permission the caller has not granted yet,
 * [Result.needsPermission] is set so the caller can ask and retry.
 */
class CommandProcessor(private val context: Context) {

    data class Result(
        val handled: Boolean,
        val reply: String,
        val needsPermission: String? = null,
        val retryText: String? = null
    )

    /**
     * Opens a screen for the user, safely.
     *
     * Two things used to kill the app here: starting an activity from a
     * service context without FLAG_ACTIVITY_NEW_TASK (a hard framework
     * exception), and an intent no installed app can handle. Both are ordinary
     * situations - a phone with no dialer app, a locked-down OEM ROM - and
     * both now come back as a plain Arabic "could not open it" line.
     */
    private fun launch(intent: Intent): Boolean = runCatching {
        if (context !is android.app.Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intent.resolveActivity(context.packageManager) == null) {
            AppLog.add("intent", "no handler for ${intent.action}")
            return false
        }
        context.startActivity(intent)
        true
    }.getOrElse { e ->
        AppLog.add("intent", "launch failed: ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    fun process(rawInput: String): Result = try {
        processUnsafe(rawInput)
    } catch (e: Throwable) {
        // A command must never take the app down: report and carry on.
        Result(
            true,
            if (isArabic(rawInput)) "مقدرتش أنفذ الأمر ده 🙏"
            else "I couldn't run that command 🙏"
        )
    }

    private fun processUnsafe(rawInput: String): Result {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return Result(false, "")
        val ar = isArabic(raw)
        val text = normalizeDigits(raw).lowercase(Locale.US)

        // ---- on-device memory (works offline, before everything else) ----
        val memResult = handleMemory(raw, text, ar)
        if (memResult != null) return memResult

        // ---- mic telemetry and the hard privacy switch ----
        if (matches(
                text, "المايك شغال", "حالة المايك", "المايك بيتسمع", "mic status",
                "is the mic on"
            )
        ) {
            val p = Prefs(context)
            val listening = VoiceSession.listening || AssistantService.instance != null
            val level = (VoiceSession.level * 100f).toInt().coerceIn(0, 100)
            val continuous = if (p.backgroundListening) "شغال" else "مقفول"
            val wake = if (p.wakeWordEnabled) "شغال (يا ألفا)" else "مقفول"
            return Result(
                true,
                if (ar) {
                    "المايك: " + (if (listening) "بيتسمع دلوقتي" else "مقفول") +
                        " · مستوى الصوت $level% · الاستماع المستمر: $continuous · كلمة التنبيه: $wake"
                } else {
                    "Mic: " + (if (listening) "listening" else "off") +
                        " · level $level% · continuous: $continuous · wake word: $wake"
                }
            )
        }

        if (matches(text, "اقفل المايك", "وقف الاستماع", "خصوصية", "mute the mic", "stop listening")) {
            val p = Prefs(context)
            p.backgroundListening = false
            p.wakeWordEnabled = false
            runCatching { AssistantService.stopNow(context) }
            VoiceSession.listening = false
            VoiceSession.level = 0f
            return Result(
                true,
                if (ar) "المايك اتقفل خلاص ومفيش حاجة بتتسجل. قول \"افتح المايك\" لما تحتاجني."
                else "The mic is off and nothing is being recorded."
            )
        }

        if (matches(text, "افتح المايك", "شغل الاستماع", "turn the mic on", "start listening again")) {
            Prefs(context).wakeWordEnabled = true
            return Result(
                true,
                if (ar) "المايك رجع شغال، وناديني \"يا ألفا\"."
                else "The mic is on again. Say \"يا ألفا\"."
            )
        }

        // Back is an intent, not a key press: it reads the screen, takes one
        // step, and proves the step landed before saying anything.
        if (matches(
                text, "ارجع", "رجوع", "اخرج من الشات", "اقفل الشات", "اطلع من الشات",
                "اخرج من المحادثة", "اطلع من المحادثة", "قفل الشات", "ارجع لورا",
                "go back", "back", "exit the chat", "leave the chat"
            )
        ) {
            return Result(true, SmartBack.exit(context, ar))
        }

        // "read on": the rest of a screen that did not fit in one answer
        if (matches(text, "كمّل الشاشة", "كمل الشاشة", "اقرا الباقي", "read more", "continue reading")) {
            return Result(true, ScreenReader.nextChunk())
        }

        // ---- Settings screens and stock-app screens: one row each ----
        handleDeepLink(text, ar)?.let { return it }

        return when {
            // "repeat that" - replay the last answer (also re-shows it in chat)
            matches(text, "repeat that", "say that again", "repeat the last", "كرر", "كررلي",
                "قول تاني", "قول تاني كده", "عيد الرد", "عيدها") -> {
                val last = Prefs(context).lastSpokenText
                Result(
                    true,
                    if (last.isBlank())
                        (if (ar) "لسه مكتبتش حاجة أعيدها 🤷" else "Nothing to repeat yet 🤷")
                    else last
                )
            }

            // Alarm / timer / reminder BEFORE the clock: "صحيني الساعة 7"
            // contains "الساعة", and used to be answered with the current time.
            matches(text, "remind", "فكرني", "فكّرني", "فكريني", "ذكرني", "ذكّرني") ->
                createReminder(raw, ar)

            matches(text, "timer", "مؤقت", "عداد") ->
                setTimer(raw, ar)

            matches(text, "alarm", "منبه", "منبّه", "صحيني", "صحّيني", "قومني") ->
                setAlarm(raw, ar)

            matches(text, "what time", "the time", "الساعه", "الساعة", "الوقت") ->
                Result(true, tellTime(ar))

            matches(text, "what's the date", "what is the date", "date today", "today's date", "التاريخ", "النهارده كام", "انهارده كام", "اليوم كام") ->
                Result(true, tellDate(ar))

            matches(text, "flashlight", "torch", "كشاف", "الفلاش", "فلاش", "النور") ->
                handleTorch(raw, ar)

            // ---- v5 commands (order matters: before the generic "open" branch) ----

            matches(text, "volume up", "raise volume", "علي الصوت", "علّي الصوت", "اعلى الصوت", "أعلى الصوت", "زود الصوت") ->
                adjustVolume(1, ar)

            matches(text, "volume down", "lower volume", "وطي الصوت", "وطّي الصوت", "اقلل الصوت", "نقص الصوت") ->
                adjustVolume(-1, ar)

            matches(text, "mute", "كتم الصوت", "اكتم الصوت", "سايلنت") ->
                adjustVolume(0, ar)

            matches(text, "play music", "pause music", "شغل الاغنية", "شغّل الأغنية", "شغل اغنية", "وقف الاغنية", "وقّف الأغنية", "بلاي", "بوز") ->
                mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, ar,
                    if (ar) "تم ▶️⏸️" else "Done ▶️⏸️")

            matches(text, "next song", "next track", "الاغنية اللي بعدها", "الأغنية اللي بعدها", "اللي بعدها") ->
                mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT, ar,
                    if (ar) "التالي ⏭️" else "Next ⏭️")

            matches(text, "previous song", "previous track", "الاغنية اللي قبلها", "الأغنية اللي قبلها", "اللي قبلها") ->
                mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS, ar,
                    if (ar) "السابق ⏮️" else "Previous ⏮️")

            matches(text, "battery", "البطارية", "الشحن", "بطاريتي") ->
                Result(true, batteryStatus(ar))

            matches(text, "brightness up", "raise brightness", "علي الإضاءة", "علّي الاضاءة", "زود الإضاءة", "زود الاضاءة", "علي الشاشة") ->
                adjustBrightness(1, ar)

            matches(text, "brightness down", "lower brightness", "وطي الإضاءة", "وطّي الاضاءة", "قلل الإضاءة", "قلل الاضاءة", "وطي الشاشة") ->
                adjustBrightness(-1, ar)

            matches(
                text, "list apps", "installed apps", "what apps", "قائمة التطبيقات",
                "التطبيقات المثبتة", "إيه التطبيقات", "ايه التطبيقات", "قولي التطبيقات"
            ) -> Result(true, appList(ar))

            matches(text, "open settings", "phone settings", "افتح الإعدادات", "افتح الاعدادات", "إعدادات الموبايل", "اعدادات الموبايل", "الإعدادات") ->
                launchIntent(
                    Intent(android.provider.Settings.ACTION_SETTINGS), ar,
                    "فتحت الإعدادات ⚙️", "Opening settings ⚙️"
                )

            matches(text, "do not disturb", "dnd", "عدم الإزعاج", "الوضع الصامت الكامل", "وضع عدم الإزعاج") ->
                launchIntent(
                    Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS), ar,
                    "فتحت إعدادات عدم الإزعاج 🔕", "Opening Do Not Disturb settings 🔕"
                )

            matches(text, "hotspot", "هوت سبوت", "نقطة الاتصال") ->
                launchIntent(
                    Intent("android.settings.TETHER_SETTINGS"), ar,
                    "فتحت إعدادات الهوت سبوت 📶", "Opening hotspot settings 📶"
                )

            matches(text, "airplane", "airplane mode", "وضع الطيران", "وضع الطيارة") ->
                launchIntent(
                    Intent(android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS), ar,
                    "فتحت وضع الطيران ✈️", "Opening airplane mode ✈️"
                )

            matches(text, "free storage", "storage left", "المساحة الفاضية", "مساحة الموبايل", "مساحة التخزين") ->
                Result(true, storageStatus(ar))

            matches(text, "free ram", "الرام الفاضية", "فاضل كام رام", "الرامات") ->
                Result(true, ramStatus(ar))

            matches(text, "network status", "internet status", "النت شغال", "فيه نت", "حالة النت", "فيه انترنت") ->
                Result(true, networkStatus(ar))

            matches(text, "app version", "your version", "اصدارك", "إصدارك", "انت اصدار كام") ->
                Result(true, appVersionStatus(ar))

            matches(text, "which model", "active model", "النموذج الشغال", "الموديل الشغال", "شغال بأي نموذج") ->
                Result(true, activeModelStatus(ar))

            matches(text, "open camera", "افتح الكاميرا", "افتحي الكاميرا", "هات صورة", "صورني") ->
                launchIntent(
                    Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE),
                    ar, "فتحت الكاميرا 📷", "Opening the camera 📷"
                )

            startsWithAny(text, "open website", "open site", "go to ", "افتح موقع ", "افتحي موقع ", "افتح سايت ") ->
                openWebsite(stripPrefix(text, ar), ar)

            startsWithAny(text, "share ", "شارك ", "شاركي ") ->
                shareText(stripPrefix(text, ar), ar)

            matches(text, "read clipboard", "what's copied", "اقرأ الحافظة", "اقري الحافظة", "ايه المنسوخ", "إيه المنسوخ") ->
                Result(true, readClipboard(ar))

            startsWithAny(text, "copy ", "انسخ ", "انسيخ ") ->
                copyToClipboard(stripPrefix(text, ar), ar)

            matches(text, "do not disturb", "dnd", "عدم الازعاج", "عدم الإزعاج", "وضع الصامت") ->
                openPanel(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
                    if (ar) "فتحت إعدادات عدم الإزعاج" else "Opening Do Not Disturb settings")

            matches(text, "airplane mode", "وضع الطيران") ->
                openPanel(Settings.ACTION_AIRPLANE_MODE_SETTINGS,
                    if (ar) "فتحت إعدادات وضع الطيران" else "Opening airplane mode settings")

            matches(text, "brightness", "سطوع", "السطوع", "ضوء الشاشة") ->
                openPanel(Settings.ACTION_DISPLAY_SETTINGS,
                    if (ar) "فتحت إعدادات الشاشة والسطوع" else "Opening display & brightness settings")

            startsWithAny(text, "map ", "maps ", "الخريطة ", "خريطة ", "افتح الخريطة على ", "افتحي الخريطة على ") ->
                openMap(stripPrefix(text, ar), ar)

            matches(text, "power menu", "power dialog", "قائمة التشغيل", "قائمة الطاقة", "عايز اقفل الموبايل") ->
                accessibilityAction(ar, { AccessibilityController.powerDialog() },
                    if (ar) "فتحت قائمة الطاقة" else "Opened the power menu")

            matches(text, "start background", "enable background", "شغل الخلفية", "شغّل الخلفية", "شغل الاستماع", "اسمعني في الخلفية") ->
                toggleBackground(true, ar)

            matches(text, "stop background", "disable background", "وقف الخلفية", "وقّف الخلفية", "قفل الخلفية", "بطء الاستماع") ->
                toggleBackground(false, ar)

            startsWithAny(text, "open ", "launch ", "start ", "افتح ", "افتحي ", "شغل ", "شغّل ", "شغلي ") ->
                openApp(stripPrefix(text, ar), ar)

            startsWithAny(text, "call ", "dial ", "اتصل ", "اتصلي ", "كلم ", "كلمني ") ->
                callContact(stripPrefix(text, ar), raw, ar)

            startsWithAny(text, "send message", "send a message", "send sms", "text ", "ابعت رسالة", "ابعث رسالة", "ابعتل", "ابعت ل") ->
                sendSms(raw, ar)

            matches(text, "whatsapp", "واتساب", "واتس اب", "واتس") ->
                openWhatsApp(raw, ar)

            startsWithAny(text, "search ", "search for ", "google ", "ابحث ", "ابحثي ", "ابحث عن ", "دور ", "دوّر ", "دوري ", "سرش ") ->
                webSearch(stripPrefix(text, ar), ar)

            matches(text, "wifi", "wi-fi", "واي فاي", "الواي فاي", "الوايفاي") ->
                openPanel(Settings.ACTION_WIFI_SETTINGS, if (ar) "فتحت إعدادات الواي فاي" else "Opening Wi-Fi settings")

            matches(text, "bluetooth", "بلوتوث", "البلوتوث") ->
                openPanel(Settings.ACTION_BLUETOOTH_SETTINGS, if (ar) "فتحت إعدادات البلوتوث" else "Opening Bluetooth settings")

            matches(text, "open settings", "الاعدادات", "الإعدادات", "settings") ->
                openPanel(Settings.ACTION_SETTINGS, if (ar) "فتحت الإعدادات" else "Opening settings")

            matches(text, "go back", "back", "ارجع", "ارجعي", "رجوع") ->
                accessibilityAction(ar, { AccessibilityController.back() }, if (ar) "رجعت خطوة لورا" else "Went back")

            matches(text, "go home", "home screen", "الرئيسية", "الشاشة الرئيسية", "روح الهوم") ->
                accessibilityAction(ar, { AccessibilityController.home() }, if (ar) "رحت للشاشة الرئيسية" else "Went home")

            matches(text, "recent apps", "recents", "التطبيقات المفتوحة", "المهام") ->
                accessibilityAction(ar, { AccessibilityController.recents() }, if (ar) "فتحت التطبيقات المفتوحة" else "Opened recent apps")

            matches(text, "open notifications", "notifications", "الاشعارات", "الإشعارات", "النوتيفيكشن") ->
                accessibilityAction(ar, { AccessibilityController.notifications() }, if (ar) "فتحت الإشعارات" else "Opened notifications")

            matches(text, "quick settings", "الاعدادات السريعة", "الإعدادات السريعة") ->
                accessibilityAction(ar, { AccessibilityController.quickSettings() }, if (ar) "فتحت الإعدادات السريعة" else "Opened quick settings")

            matches(text, "lock the phone", "lock screen", "اقفل الشاشة", "اقفلي الشاشة", "اقفل الموبايل") ->
                accessibilityAction(ar, { AccessibilityController.lockScreen() }, if (ar) "قفلت الشاشة" else "Screen locked")

            matches(text, "screenshot", "take a screenshot", "سكرين شوت", "لقطة شاشة", "خد سكرين") ->
                accessibilityAction(ar, { AccessibilityController.takeScreenshot() }, if (ar) "خدت لقطة شاشة" else "Took a screenshot")

            matches(text, "scroll down", "انزل تحت", "انزلي تحت", "اسكرول تحت") ->
                accessibilityAction(ar, { AccessibilityController.scroll(true) }, if (ar) "نزلت لتحت" else "Scrolled down")

            matches(text, "scroll up", "اطلع فوق", "اطلعي فوق", "اسكرول فوق") ->
                accessibilityAction(ar, { AccessibilityController.scroll(false) }, if (ar) "طلعت لفوق" else "Scrolled up")

            startsWithAny(text, "type ", "اكتب ", "اكتبي ") ->
                typeIntoFocused(stripPrefix(text, ar), ar)

            else -> Result(false, "")
        }
    }

    // ---------- accessibility-backed commands ----------

    private fun accessibilityAction(ar: Boolean, action: () -> Boolean, doneReply: String): Result {
        if (!AccessibilityController.isEnabled(context)) {
            return Result(
                true,
                if (ar) "التحكم ده محتاج تفعّل خدمة Alpha AI في الإعدادات > إمكانية الوصول الأول"
                else "This needs the Alpha AI accessibility service enabled in Settings > Accessibility first"
            )
        }
        val ok = action()
        if (ok) return Result(true, doneReply)
        // Enabled but not answering is a different problem from "not enabled":
        // the process was restarted and the system has not re-bound yet.
        return Result(
            true,
            when {
                !AccessibilityController.isBound() && ar ->
                    "الخدمة مفعّلة بس لسه بتتصل. جرب الأمر تاني بعد ثانية، ولو فضلت كده اقفل التفعيل وشغّله تاني."
                !AccessibilityController.isBound() ->
                    "The service is enabled but not connected yet. Try again in a second; if it stays like that, toggle it off and on."
                ar -> "مقدرتش أنفذها دلوقتي"
                else -> "I couldn't do that right now"
            }
        )
    }

    private fun typeIntoFocused(text: String, ar: Boolean): Result {
        if (text.isBlank()) {
            return Result(true, if (ar) "قولي أكتب إيه" else "Tell me what to type")
        }
        return accessibilityAction(ar, { AccessibilityController.typeText(text) },
            if (ar) "كتبتها" else "Typed it")
    }

    // ---------- command handlers ----------

    // ---------- v5 command handlers ----------

    // ---------- on-device long-term memory ----------

    /**
     * "افتكر ان اسمي معاذ" / "انسى اسمي" / "إيه اللي فاكره عني؟"
     * Facts are stored locally and injected into the model's system prompt.
     */
    private fun handleMemory(raw: String, text: String, ar: Boolean): Result? {
        val prefs = Prefs(context)
        val lower = raw.trim()
        val lowerCased = lower.lowercase(java.util.Locale.US)
        fun after(prefixes: List<String>): String? {
            for (p in prefixes) {
                val idx = lowerCased.indexOf(p)
                if (idx >= 0) return lower.substring(idx + p.length).trim()
            }
            return null
        }

        // List memories
        if (matches(text, "ايه اللي فاكره عني", "إيه اللي فاكره عني", "فاكر ايه عني",
                "what do you remember", "قولي ايه اللي عارفه عني")) {
            val facts = prefs.memories()
            return Result(
                true, if (facts.isEmpty())
                    if (ar) "لسه مفيش حاجة متسجلة. قولي \"افتكر ان...\" وهفكرها."
                    else "Nothing saved yet. Say \"remember that...\""
                else (if (ar) "ده اللي فاكره عنك:\n" else "Here is what I remember:\n") +
                    facts.joinToString("\n") { "• $it" }
            )
        }

        // Clear all
        if (matches(text, "انسى كل حاجة", "امسح كل الذاكرة", "forget everything", "clear memory")) {
            prefs.clearMemories()
            return Result(true, if (ar) "نسيت كل حاجة متسجلة 🧹" else "All memories cleared 🧹")
        }

        // Forget one
        after(listOf("انسى ان", "انسى إن", "انسى", "انسا", "forget that", "forget"))?.let { targetRaw ->
            // only treat as a command when the phrase starts the sentence
            if (!lower.startsWith("انسى") && !lower.startsWith("انسا") &&
                !lower.lowercase(java.util.Locale.US).startsWith("forget")
            ) return@let null
            val target = targetRaw.trim()
            if (target.isEmpty()) {
                return Result(true, if (ar) "انسى إيه بالظبط؟" else "Forget what exactly?")
            }
            val removed = prefs.removeMemory(target)
            return Result(
                true, if (removed) if (ar) "نسيتها خلاص 👍" else "Forgotten 👍"
                else if (ar) "مش لاقي حاجة متسجلة عن كده." else "I don't have anything saved about that."
            )
        }

        // Remember
        after(listOf("افتكر ان", "افتكر إن", "افتكري ان", "خلي بالك ان", "خلي بالك إن",
            "remember that", "remember"))?.let { factRaw ->
            val starts = lower.startsWith("افتكر") || lower.startsWith("خلي بالك") ||
                lower.lowercase(java.util.Locale.US).startsWith("remember")
            if (!starts) return@let null
            val fact = factRaw.trim()
            if (fact.isEmpty()) {
                return Result(true, if (ar) "أفتكر إيه؟ قولها كاملة 😊" else "Remember what? Tell me the full fact 😊")
            }
            prefs.addMemory(fact)
            return Result(
                true, if (ar) "اتسجلت في ذاكرتي ✅ هفضل فاكرها حتى لو قفلت التطبيق."
                else "Saved to my on-device memory ✅ I'll remember it across chats."
            )
        }
        return null
    }

    /** Screen brightness up/down; asks for the write-settings grant once. */
    private fun adjustBrightness(direction: Int, ar: Boolean): Result = runCatching {
        if (!android.provider.Settings.System.canWrite(context)) {
            val intent = Intent(
                android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                android.net.Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launch(intent)
            return Result(
                true, if (ar) "محتاج إذن تعديل الإعدادات مرة واحدة - فتحتلك الصفحة، فعله وقولي تاني."
                else "I need the modify-settings permission once - the page is open, allow it and ask again."
            )
        }
        val resolver = context.contentResolver
        val current = android.provider.Settings.System.getInt(
            resolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128
        )
        val next = (current + direction * 40).coerceIn(10, 255)
        android.provider.Settings.System.putInt(
            resolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, next
        )
        Result(
            true, if (direction > 0) {
                if (ar) "عليت الإضاءة 🔆" else "Brightness up 🔆"
            } else if (ar) "وطيت الإضاءة 🔅" else "Brightness down 🔅"
        )
    }.getOrElse {
        Result(true, if (ar) "مقدرتش أظبط الإضاءة دلوقتي" else "Couldn't adjust brightness right now")
    }

    private fun adjustVolume(direction: Int, ar: Boolean): Result = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        when (direction) {
            0 -> am.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.ADJUST_MUTE,
                android.media.AudioManager.FLAG_SHOW_UI
            )
            else -> am.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                if (direction > 0) android.media.AudioManager.ADJUST_RAISE
                else android.media.AudioManager.ADJUST_LOWER,
                android.media.AudioManager.FLAG_SHOW_UI
            )
        }
        Result(
            true, when {
                direction > 0 -> if (ar) "عليت الصوت 🔊" else "Volume up 🔊"
                direction < 0 -> if (ar) "وطيت الصوت 🔉" else "Volume down 🔉"
                else -> if (ar) "الصوت اتكتم 🔇" else "Muted 🔇"
            }
        )
    }.getOrElse {
        Result(true, if (ar) "مقدرتش أتحكم في الصوت" else "Couldn't change the volume")
    }

    private fun mediaKey(keyCode: Int, ar: Boolean, reply: String): Result = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val down = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode)
        val up = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode)
        am.dispatchMediaKeyEvent(down)
        am.dispatchMediaKeyEvent(up)
        Result(true, reply)
    }.getOrElse {
        Result(true, if (ar) "مفيش مشغل وسائط شغال دلوقتي" else "No media player is active right now")
    }

    private fun batteryStatus(ar: Boolean): String = runCatching {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (ar) "البطارية $level% 🔋" else "Battery is at $level% 🔋"
    }.getOrElse { if (ar) "مش قادر أقرا البطارية" else "Can't read the battery level" }

    private fun storageStatus(ar: Boolean): String = runCatching {
        val free = android.os.StatFs(context.filesDir.absolutePath).availableBytes
        if (ar) "المساحة الفاضية: ${ModelCatalog.formatSize(free)}" else "Free storage: ${ModelCatalog.formatSize(free)}"
    }.getOrElse { if (ar) "مش قادر أقرا المساحة" else "Can't read storage" }

    private fun ramStatus(ar: Boolean): String = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (ar) "الرام الفاضية: ${ModelCatalog.formatSize(info.availMem)} من ${ModelCatalog.formatSize(info.totalMem)}"
        else "Free RAM: ${ModelCatalog.formatSize(info.availMem)} of ${ModelCatalog.formatSize(info.totalMem)}"
    }.getOrElse { if (ar) "مش قادر أقرا الرام" else "Can't read RAM" }

    private fun networkStatus(ar: Boolean): String = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        when {
            caps == null -> if (ar) "مفيش نت دلوقتي ❌" else "No internet right now ❌"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ->
                if (ar) "النت شغال على الواي فاي ✅" else "Online on Wi-Fi ✅"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ->
                if (ar) "النت شغال على باقة الموبايل ✅" else "Online on mobile data ✅"
            else -> if (ar) "النت شغال ✅" else "Online ✅"
        }
    }.getOrElse { if (ar) "مش قادر أشوف حالة النت" else "Can't check the network" }

    private fun appVersionStatus(ar: Boolean): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (ar) "أنا Alpha AI إصدار ${info.versionName} 🤖" else "I'm Alpha AI version ${info.versionName} 🤖"
    }.getOrElse { "Alpha AI" }

    private fun activeModelStatus(ar: Boolean): String = runCatching {
        val prefs = Prefs(context)
        val provider = CloudProviders.byId(prefs.cloudProvider)
        if (prefs.apiKey.isBlank()) {
            if (ar) "مفيش مفتاح متسجل - حط مفتاح مجاني من تاب More"
            else "No cloud key yet - add a free one in the More tab"
        } else {
            val model = prefs.effectiveCloudModel()
            if (ar) "شغال على ${provider.label} · $model (محتاج نت)"
            else "Running on ${provider.label} · $model (needs a connection)"
        }
    }.getOrElse { "Alpha AI" }

    private fun launchIntent(intent: Intent, ar: Boolean, arReply: String, enReply: String): Result =
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launch(intent)
            Result(true, if (ar) arReply else enReply)
        }.getOrElse {
            Result(true, if (ar) "مقدرتش أفتحها دلوقتي" else "Couldn't open that right now")
        }

    private fun openWebsite(query: String, ar: Boolean): Result {
        var site = query.trim()
        if (site.isEmpty()) {
            return Result(true, if (ar) "قولي اسم الموقع" else "Tell me the site")
        }
        if (!site.startsWith("http")) site = "https://$site"
        if (!site.substringAfter("http").contains(".")) site = "$site.com"
        return launchIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse(site)),
            ar, "فتحت الموقع 🌐", "Opening the site 🌐"
        )
    }

    private fun shareText(text: String, ar: Boolean): Result {
        if (text.isBlank()) {
            return Result(true, if (ar) "قولي أشارك إيه" else "Tell me what to share")
        }
        return launchIntent(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }, null
            ),
            ar, "فتحت المشاركة 📤", "Opening share 📤"
        )
    }

    private fun readClipboard(ar: Boolean): String = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
        when {
            text.isNullOrBlank() -> if (ar) "الحافظة فاضية" else "The clipboard is empty"
            ar -> "المنسوخ دلوقتي: $text"
            else -> "Clipboard says: $text"
        }
    }.getOrElse { if (ar) "مش قادر أقرا الحافظة" else "Can't read the clipboard" }

    private fun copyToClipboard(text: String, ar: Boolean): Result {
        if (text.isBlank()) {
            return Result(true, if (ar) "قولي أنسخ إيه" else "Tell me what to copy")
        }
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Alpha AI", text))
            Result(true, if (ar) "اتنسخ ✅" else "Copied ✅")
        }.getOrElse {
            Result(true, if (ar) "مقدرتش أنسخ" else "Couldn't copy")
        }
    }

    private fun openMap(query: String, ar: Boolean): Result {
        if (query.isBlank()) {
            return Result(true, if (ar) "قولي عايز الخريطة على فين" else "Tell me where to show on the map")
        }
        val uri = Uri.parse("geo:0,0?q=" + Uri.encode(query))
        return launchIntent(
            Intent(Intent.ACTION_VIEW, uri),
            ar, "فتحت الخريطة على $query 🗺️", "Opening the map for $query 🗺️"
        )
    }

    private fun toggleBackground(on: Boolean, ar: Boolean): Result {
        val prefs = Prefs(context)
        return if (on) {
            if (prefs.apiKey.isBlank()) {
                Result(true, if (ar) "حط مفتاح السحابة الأول من تاب More عشان وضع الخلفية يشتغل"
                else "Add your cloud key in the More tab first")
            } else {
                prefs.backgroundListening = true
                AssistantService.start(context)
                Result(true, if (ar) "وضع الخلفية اشتغل - هسمعك وانت بره التطبيق 👂"
                else "Background mode on - I'm listening outside the app 👂")
            }
        } else {
            prefs.backgroundListening = false
            AssistantService.stop(context)
            Result(true, if (ar) "وضع الخلفية اتقفل" else "Background mode off")
        }
    }

    private fun tellTime(ar: Boolean): String {
        val time = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        return if (ar) "الساعة دلوقتي $time" else "It's $time right now"
    }

    private fun tellDate(ar: Boolean): String {
        val locale = if (ar) Locale("ar", "EG") else Locale.US
        val date = SimpleDateFormat("EEEE، d MMMM yyyy", locale).format(Date())
        return if (ar) "النهارده $date" else "Today is $date"
    }

    private fun handleTorch(raw: String, ar: Boolean): Result {
        if (!hasPermission(Manifest.permission.CAMERA)) {
            return Result(
                handled = true,
                reply = if (ar) "محتاج إذن الكاميرا عشان أتحكم في الفلاش" else "I need camera permission to control the flashlight",
                needsPermission = Manifest.permission.CAMERA,
                retryText = raw
            )
        }
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                try {
                    cm.getCameraCharacteristics(id)
                        .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } catch (e: Exception) { false }
            }
            if (cameraId == null) {
                Result(true, if (ar) "مفيش فلاش متاح على الجهاز ده" else "No flashlight available on this device")
            } else {
                val lower = raw.lowercase(Locale.US)
                val turnOn = when {
                    matches(lower, "off", "اطفي", "اطفى", "أطفئ", "اقفل", "قفل") -> false
                    matches(lower, "on", "شغل", "شغّل", "افتح", "ولع", "ولّع") -> true
                    else -> !torchOn
                }
                cm.setTorchMode(cameraId, turnOn)
                torchOn = turnOn
                Result(true, if (ar) (if (turnOn) "الفلاش اتولّع 🔦" else "الفلاش اتقفل") else (if (turnOn) "Flashlight on 🔦" else "Flashlight off"))
            }
        } catch (e: Exception) {
            Result(true, if (ar) "مقدرتش أتحكم في الفلاش" else "Couldn't control the flashlight")
        }
    }

    /**
     * The launchable apps, by the name he would say. The model asks for this
     * when it does not know what is installed, so it can then call open_app
     * with a name that actually resolves.
     */
    private fun appList(ar: Boolean): String {
        return try {
            val pm = context.packageManager
            val apps = if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            val launchable = apps.filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            AppLog.add("apps", "visible=${apps.size} launchable=${launchable.size}")
            val names = launchable
                .map { pm.getApplicationLabel(it).toString() }
                .distinct()
                .sorted()
                .take(40)
            if (names.isEmpty()) {
                if (ar) "مفيش تطبيقات ظاهرة أقدر أفتحها" else "No launchable apps found"
            } else {
                (if (ar) "التطبيقات المتاحة: " else "Apps: ") + names.joinToString("، ")
            }
        } catch (e: Throwable) {
            AppLog.add("action", "app list failed: ${e.javaClass.simpleName}")
            if (ar) "مقدرتش أجيب قائمة التطبيقات" else "Could not read the app list"
        }
    }

    private fun openApp(queryRaw: String, ar: Boolean): Result {
        val query = queryRaw.trim()
        if (query.isEmpty()) {
            return Result(true, if (ar) "قولي اسم التطبيق اللي عايز تفتحه" else "Tell me which app to open")
        }
        return try {
            val pm = context.packageManager
            val apps = if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            settingsIntentFor(query)?.let { intent ->
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launch(intent)
                return Result(true, if (ar) "فتحت ${settingsLabel(query)} ⚙️" else "Opening ${settingsLabel(query)} ⚙️")
            }
            val match = findBestApp(pm, apps, query)
            if (match == null) {
                // Never claim an app is not installed: visibility can hide it,
                // and he uses WhatsApp every day. Offer the closest names.
                val near = suggestApps(pm, apps, query)
                if (near.isNotEmpty()) {
                    Result(
                        true,
                        if (ar) "مفيش تطبيق بالاسم ده ظاهر ليّا. تقصد: ${near.joinToString("، ")}؟"
                        else "I can't see an app by that name. Did you mean: ${near.joinToString(", ")}?"
                    )
                } else {
                    Result(
                        true,
                        if (ar) "مش شايف أي تطبيق بالاسم ده. قولي اسمه زي ما هو مكتوب على الشاشة."
                        else "I can't see an app by that name. Tell me the name as it appears on the screen."
                    )
                }
            } else {
                val label = pm.getApplicationLabel(match).toString()
                val intent = pm.getLaunchIntentForPackage(match.packageName)
                    ?: Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(match.packageName)
                        .takeIf { it.resolveActivity(pm) != null }
                if (intent == null) {
                    Result(true, if (ar) "$label مش بتتفتح من هنا" else "$label cannot be opened from here")
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    launch(intent)
                    Result(true, if (ar) "فتحت $label ✅" else "Opening $label ✅")
                }
            }
        } catch (e: Exception) {
            Result(true, if (ar) "حصلت مشكلة وأنا بفتح التطبيق" else "Something went wrong opening the app")
        }
    }

    /**
     * Arabic-aware fuzzy app matching: "واتس" must find WhatsApp and "يوتيوب"
     * must find YouTube. Exact label equality fails on all of those, so
     * labels, package names and a small alias table are normalised and
     * compared by containment, then by edit distance.
     */
    private fun findBestApp(
        pm: PackageManager,
        apps: List<android.content.pm.ApplicationInfo>,
        queryRaw: String
    ): android.content.pm.ApplicationInfo? {
        val query = stripArticle(normalizeArabic(queryRaw))
        if (query.isBlank()) return null
        // System apps without a launcher icon are still apps he may name
        // ("الساعة", "التقويم"), so they are not filtered out here.
        val launchable = apps.filter {
            pm.getLaunchIntentForPackage(it.packageName) != null ||
                (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        }
        APP_ALIASES.forEach { (pkgPart, aliases) ->
            if (aliases.any { stripArticle(normalizeArabic(it)) == query }) {
                launchable.firstOrNull { it.packageName.contains(pkgPart, ignoreCase = true) }
                    ?.let { return it }
            }
        }
        launchable.firstOrNull { app ->
            val label = stripArticle(normalizeArabic(pm.getApplicationLabel(app).toString()))
            label.contains(query) || app.packageName.contains(query, ignoreCase = true)
        }?.let { return it }
        return launchable
            .map { it to normalizeArabic(pm.getApplicationLabel(it).toString()) }
            .filter { (_, label) -> label.isNotBlank() }
            .minByOrNull { (_, label) -> editDistance(label.take(query.length + 2), query) }
            ?.takeIf { (_, label) -> editDistance(label.take(query.length + 2), query) <= 2 }
            ?.first
    }

    /**
     * A dedicated Settings screen when he names one. Launching the Settings app
     * and hunting through it is slower and fails more often than the intent.
     */
    private fun settingsIntentFor(queryRaw: String): Intent? {
        val q = stripArticle(normalizeArabic(queryRaw))
        val hit = SETTINGS_SCREENS.entries.firstOrNull { (_, v) ->
            v.first.any { stripArticle(normalizeArabic(it)) == q }
        } ?: return null
        return runCatching { Intent(hit.value.second) }.getOrNull()
    }

    private fun settingsLabel(queryRaw: String): String {
        val q = stripArticle(normalizeArabic(queryRaw))
        return SETTINGS_SCREENS.values.firstOrNull { v ->
            v.first.any { stripArticle(normalizeArabic(it)) == q }
        }?.first?.firstOrNull() ?: queryRaw
    }

    private val SETTINGS_SCREENS: Map<String, Pair<List<String>, String>> = mapOf(
        "wifi" to (listOf("واي فاي", "الواي فاي", "wifi", "الشبكة") to android.provider.Settings.ACTION_WIFI_SETTINGS),
        "bluetooth" to (listOf("بلوتوث", "البلوتوث", "bluetooth") to android.provider.Settings.ACTION_BLUETOOTH_SETTINGS),
        "battery" to (listOf("البطارية", "بطارية", "battery") to android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS),
        "display" to (listOf("الشاشة", "شاشة", "display") to android.provider.Settings.ACTION_DISPLAY_SETTINGS),
        "sound" to (listOf("الصوت", "صوت", "sound") to android.provider.Settings.ACTION_SOUND_SETTINGS),
        "apps" to (listOf("التطبيقات", "تطبيقات", "apps") to android.provider.Settings.ACTION_APPLICATION_SETTINGS),
        "accessibility" to (listOf("إمكانية الوصول", "امكانية الوصول", "accessibility") to android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
        "location" to (listOf("الموقع", "موقع", "location") to android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS),
        "developer" to (listOf("خيارات المطور", "المطور", "developer") to android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        "storage" to (listOf("التخزين", "storage") to android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        "data" to (listOf("البيانات", "data") to android.provider.Settings.ACTION_DATA_ROAMING_SETTINGS),
        "settings" to (listOf("الإعدادات", "الاعدادات", "settings") to android.provider.Settings.ACTION_SETTINGS)
    )

    /** Up to three closest app names, for "تقصد ...؟" instead of a denial. */
    private fun suggestApps(
        pm: PackageManager,
        apps: List<android.content.pm.ApplicationInfo>,
        queryRaw: String
    ): List<String> {
        return runCatching {
            val query = stripArticle(normalizeArabic(queryRaw))
            apps.filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { pm.getApplicationLabel(it).toString() to it.packageName }
                .map { (label, pkg) ->
                    val l = stripArticle(normalizeArabic(label))
                    val p = normalizeArabic(pkg)
                    val d = minOf(
                        editDistance(l.take(query.length + 2), query),
                        editDistance(p.take(query.length + 2), query)
                    )
                    Triple(label, pkg, d)
                }
                .sortedBy { it.third }
                .take(3)
                .map { it.first }
                .distinct()
        }.getOrDefault(emptyList())
    }

    /**
     * Arabic names arrive with the definite article ("الواتس", "اليوتيوب"),
     * and the article is not part of the name: strip it before comparing.
     */
    private fun stripArticle(text: String): String {
        if (text.length > 3 && text.startsWith("ال")) return text.substring(2)
        return text
    }

    /** Drops Arabic diacritics and unifies alef/ya/ta-marbuta variants. */
    private fun normalizeArabic(text: String): String =
        text.lowercase(Locale.US)
            .replace(Regex("[\\u064B-\\u0652]"), "")
            .replace("\u0640", "")
            .replace('\u0623', '\u0627').replace('\u0625', '\u0627').replace('\u0622', '\u0627')
            .replace('\u0649', '\u064A').replace('\u0629', '\u0647')
            .replace(Regex("[^\\p{L}\\p{N}]+"), "")
            .trim()

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            prev = cur
        }
        return prev[b.length]
    }

    private val APP_ALIASES: Map<String, List<String>> = mapOf(
        "whatsapp" to listOf(
            "واتس", "واتساب", "وتس", "واتس اب", "الواتس", "الواتساب", "whatsapp", "whats app"
        ),
        "facebook" to listOf("فيسبوك", "فيس", "facebook"),
        "instagram" to listOf("انستجرام", "انستا", "انستقرام", "instagram", "insta"),
        "youtube" to listOf("يوتيوب", "youtube"),
        "telegram" to listOf("تليجرام", "تلجرام", "تيليجرام", "تليغرام", "telegram"),
        "tiktok" to listOf("تيك توك", "تيكتوك", "tiktok"),
        "twitter" to listOf("تويتر", "twitter"),
        "com.google.android.gm" to listOf("جيميل", "gmail", "ايميل"),
        "chrome" to listOf("كروم", "المتصفح", "chrome"),
        "maps" to listOf("خرايط", "الخرايط", "maps"),
        "camera" to listOf("كاميرا", "الكاميرا", "camera"),
        "settings" to listOf("الاعدادات", "اعدادات", "settings"),
        "dialer" to listOf("التليفون", "phone", "dialer"),
        "mms" to listOf("الرسايل", "رسايل", "messages", "sms"),
        "spotify" to listOf("سبوتيفاي", "spotify"),
        "photos" to listOf("الصور", "معرض", "المعرض", "photos", "gallery"),
        "clock" to listOf("الساعة", "ساعة", "clock", "alarm"),
        "calendar" to listOf("التقويم", "calendar"),
        "com.android.vending" to listOf("بلاي ستور", "متجر بلاي", "play store", "play")
    )

    private fun callContact(targetRaw: String, original: String, ar: Boolean): Result {
        val target = targetRaw.trim()
        if (target.isEmpty()) {
            return Result(true, if (ar) "قولي مين اللي عايز تتصل بيه" else "Tell me who to call")
        }
        val digits = target.filter { it.isDigit() || it == '+' }
        if (digits.length >= 3) {
            dial(digits)
            return Result(true, if (ar) "بجهز مكالمة لـ $digits" else "Dialing $digits")
        }
        if (!hasPermission(Manifest.permission.READ_CONTACTS)) {
            return Result(
                handled = true,
                reply = if (ar) "محتاج إذن جهات الاتصال عشان ألاقي الرقم" else "I need contacts permission to find the number",
                needsPermission = Manifest.permission.READ_CONTACTS,
                retryText = original
            )
        }
        val number = findContactNumber(target)
        return if (number == null) {
            Result(true, if (ar) "مش لاقي \"$target\" في جهات الاتصال" else "Couldn't find \"$target\" in your contacts")
        } else {
            dial(number)
            Result(true, if (ar) "بجهز مكالمة لـ $target" else "Dialing $target")
        }
    }

    private fun setAlarm(raw: String, ar: Boolean): Result {
        val (hour, minute) = parseTime(raw) ?: return Result(
            true,
            if (ar) "قولي الساعة كام، مثلاً: منبه الساعة 7 الصبح" else "Tell me the time, e.g. set alarm for 7:30 am"
        )
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launch(intent)
            Result(true, if (ar) "بضبط المنبه على $hour:${"%02d".format(minute)} ⏰" else "Setting an alarm for $hour:${"%02d".format(minute)} ⏰")
        } catch (e: Exception) {
            Result(true, if (ar) "مفيش تطبيق منبه متاح" else "No clock app available for alarms")
        }
    }

    private fun setTimer(raw: String, ar: Boolean): Result {
        val seconds = parseDurationSeconds(raw) ?: return Result(
            true,
            if (ar) "قولي المدة، مثلاً: مؤقت 5 دقايق" else "Tell me the duration, e.g. timer for 5 minutes"
        )
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launch(intent)
            Result(true, if (ar) "بضبط مؤقت $seconds ثانية ⏱️" else "Setting a timer for $seconds seconds ⏱️")
        } catch (e: Exception) {
            Result(true, if (ar) "مفيش تطبيق ساعة متاح للمؤقت" else "No clock app available for timers")
        }
    }

    private fun createReminder(raw: String, ar: Boolean): Result {
        return try {
            val title = raw.replace(Regex("(?i)remind me to|remind me|reminder|فكرني|فكّرني|فكريني|ذكرني|ذكّرني"), "").trim()
                .ifBlank { if (ar) "تذكير" else "Reminder" }
            val intent = Intent(Intent.ACTION_INSERT)
                .setData(android.provider.CalendarContract.Events.CONTENT_URI)
                .putExtra(android.provider.CalendarContract.Events.TITLE, title)
                .putExtra(
                    android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME,
                    System.currentTimeMillis() + 60 * 60 * 1000
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launch(intent)
            Result(true, if (ar) "فتحت التقويم عشان تحفظ التذكير 📅" else "Opening your calendar to save the reminder 📅")
        } catch (e: Exception) {
            Result(true, if (ar) "مفيش تطبيق تقويم متاح" else "No calendar app available")
        }
    }

    private fun sendSms(raw: String, ar: Boolean): Result {
        return try {
            val intent = Intent(Intent.ACTION_SENDTO).apply {
                data = Uri.parse("smsto:")
                putExtra("sms_body", raw)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launch(intent)
            Result(true, if (ar) "فتحت تطبيق الرسايل ✉️" else "Opening your messaging app ✉️")
        } catch (e: Exception) {
            Result(true, if (ar) "مفيش تطبيق رسايل متاح" else "No messaging app available")
        }
    }

    private fun openWhatsApp(raw: String, ar: Boolean): Result {
        return try {
            val digits = normalizeDigits(raw).filter { it.isDigit() }
            val intent = if (digits.length >= 8) {
                Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits"))
            } else {
                context.packageManager.getLaunchIntentForPackage("com.whatsapp")
            }
            if (intent == null) {
                Result(true, if (ar) "واتساب مش متسطب على الموبايل" else "WhatsApp is not installed")
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launch(intent)
                Result(true, if (ar) "فتحت واتساب ✅" else "Opening WhatsApp ✅")
            }
        } catch (e: Exception) {
            Result(true, if (ar) "حصلت مشكلة وأنا بفتح واتساب" else "Something went wrong opening WhatsApp")
        }
    }

    private fun webSearch(queryRaw: String, ar: Boolean): Result {
        val query = queryRaw.trim()
        if (query.isEmpty()) {
            return Result(true, if (ar) "قولي عايز تبحث عن إيه" else "Tell me what to search for")
        }
        return try {
            val intent = Intent(Intent.ACTION_WEB_SEARCH)
                .putExtra(SearchManager.QUERY, query)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launch(intent)
            Result(true, if (ar) "ببحث عن \"$query\" 🔎" else "Searching for \"$query\" 🔎")
        } catch (e: Exception) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(query)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                launch(intent)
                Result(true, if (ar) "ببحث عن \"$query\" 🔎" else "Searching for \"$query\" 🔎")
            } catch (e2: Exception) {
                Result(true, if (ar) "مفيش متصفح متاح للبحث" else "No browser available for search")
            }
        }
    }

    private fun openPanel(action: String, reply: String): Result {
        return try {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            launch(intent)
            Result(true, reply)
        } catch (e: Exception) {
            Result(true, "Couldn't open that panel")
        }
    }

    // ---------- helpers ----------

    private fun dial(number: String) {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launch(intent)
    }

    private fun findContactNumber(name: String): String? {
        return try {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val cursor = context.contentResolver.query(
                uri, projection,
                ContactsContract.Contacts.DISPLAY_NAME + " LIKE ?",
                arrayOf("%$name%"), null
            )
            cursor?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Returns hour (0-23) to minute, or null when no time was found. */
    private fun parseTime(raw: String): Pair<Int, Int>? {
        val text = normalizeDigits(raw).lowercase(Locale.US)
        val regex = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|ص|م)?")
        val m = regex.find(text) ?: return null
        var hour = m.groupValues[1].toIntOrNull() ?: return null
        val minute = m.groupValues[2].toIntOrNull() ?: 0
        val marker = m.groupValues[3]
        val isMorning = marker == "am" || marker == "ص" ||
            matches(text, "الصبح", "morning", "الفجر")
        val isEvening = marker == "pm" || marker == "م" ||
            matches(text, "بالليل", "night", "العشيه", "بعد الضهر", "الظهر")
        if (hour > 24 || minute > 59) return null
        if (isEvening && hour < 12) hour += 12
        if (isMorning && hour == 12) hour = 0
        if (hour >= 24) return null
        return hour to minute
    }

    /** Parses "5 minutes", "30 seconds", "5 دقايق", "دقيقتين" into seconds. */
    private fun parseDurationSeconds(raw: String): Int? {
        val text = normalizeDigits(raw).lowercase(Locale.US)
        val num = Regex("\\d+").find(text)?.value?.toIntOrNull()
        return when {
            num == null && matches(text, "دقيقتين") -> 2 * 60
            num == null && matches(text, "دقيقة") -> 60
            num == null -> null
            matches(text, "second", "ثانية", "ثواني", "ثوان") -> num
            matches(text, "hour", "ساعة", "ساعات") -> num * 3600
            else -> num * 60 // default unit: minutes (دقيقة / دقايق / minutes)
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED

    private fun matches(text: String, vararg keys: String): Boolean =
        keys.any { text.contains(it) }

    private fun startsWithAny(text: String, vararg prefixes: String): Boolean =
        prefixes.any { text.startsWith(it) }

    private fun stripPrefix(text: String, ar: Boolean): String {
        val prefixes = listOf(
            "open ", "launch ", "start ", "افتح ", "افتحي ", "شغل ", "شغّل ", "شغلي ",
            "call ", "dial ", "اتصل ", "اتصلي ", "كلم ", "كلمني ",
            "search for ", "search ", "google ", "ابحث عن ", "ابحث ", "ابحثي ",
            "دور ", "دوّر ", "دوري ", "سرش ",
            "بـ", "على ", "عن "
        )
        var t = text.trim()
        for (p in prefixes) {
            if (t.startsWith(p)) {
                t = t.removePrefix(p).trim()
                break
            }
        }
        return t
    }

    /** Converts Arabic-Indic digits (٠١٢٣...) to ASCII digits. */
    private fun normalizeDigits(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            sb.append(
                when (c) {
                    in '\u0660'..'\u0669' -> '0' + (c - '\u0660')
                    in '\u06F0'..'\u06F9' -> '0' + (c - '\u06F0')
                    else -> c
                }
            )
        }
        return sb.toString()
    }

    private fun isArabic(s: String): Boolean = s.any { it in '\u0600'..'\u06FF' }

    companion object {
        private var torchOn = false
    }

    /**
     * One row per screen this app can open directly.
     *
     * Every entry is a real destination, not a description: the key list is
     * what the user says (Arabic or English), the intent is the exact screen,
     * and the reply is what he hears after it opens. Adding a screen is one
     * row here and one tool row in [ToolRegistry].
     */
    private class DeepLink(
        val tool: String,
        val keys: List<String>,
        val intent: () -> Intent,
        val ar: String,
        val en: String
    )

    private val deepLinks: List<DeepLink> by lazy {
        listOf(
            DeepLink(
                "settings_display",
                listOf("إعدادات الشاشة", "اعدادات الشاشة", "display settings", "screen settings"),
                { Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS) },
                "فتحت إعدادات الشاشة 🖥️", "Opening display settings 🖥️"
            ),
            DeepLink(
                "settings_sound",
                listOf("إعدادات الصوت", "اعدادات الصوت", "sound settings"),
                { Intent(android.provider.Settings.ACTION_SOUND_SETTINGS) },
                "فتحت إعدادات الصوت 🔊", "Opening sound settings 🔊"
            ),
            DeepLink(
                "settings_apps",
                listOf("إدارة التطبيقات", "ادارة التطبيقات", "app settings", "manage apps"),
                { Intent(android.provider.Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS) },
                "فتحت إدارة التطبيقات 📦", "Opening app management 📦"
            ),
            DeepLink(
                "settings_storage",
                listOf("إعدادات التخزين", "اعدادات التخزين", "storage settings"),
                { Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS) },
                "فتحت إعدادات التخزين 💾", "Opening storage settings 💾"
            ),
            DeepLink(
                "settings_accessibility",
                listOf("إعدادات الوصول", "اعدادات الوصول", "accessibility settings"),
                { Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS) },
                "فتحت إعدادات الوصول ♿", "Opening accessibility settings ♿"
            ),
            DeepLink(
                "settings_location",
                listOf("إعدادات الموقع", "اعدادات الموقع", "location settings"),
                { Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS) },
                "فتحت إعدادات الموقع 📍", "Opening location settings 📍"
            ),
            DeepLink(
                "settings_developer",
                listOf("خيارات المطور", "خيارات المطورين", "developer options"),
                { Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) },
                "فتحت خيارات المطور 🛠️", "Opening developer options 🛠️"
            ),
            DeepLink(
                "settings_language",
                listOf("لغة الموبايل", "لغة الجهاز", "language settings"),
                { Intent(android.provider.Settings.ACTION_LOCALE_SETTINGS) },
                "فتحت إعدادات اللغة 🌐", "Opening language settings 🌐"
            ),
            DeepLink(
                "settings_battery_saver",
                listOf("موفر البطارية", "توفير البطارية", "battery saver"),
                { Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS) },
                "فتحت موفر البطارية 🔋", "Opening battery saver 🔋"
            ),
            DeepLink(
                "settings_datetime",
                listOf("تاريخ ووقت الموبايل", "وقت وتاريخ الموبايل", "date and time settings"),
                { Intent(android.provider.Settings.ACTION_DATE_SETTINGS) },
                "فتحت إعدادات التاريخ والوقت 🕒", "Opening date and time settings 🕒"
            ),
            DeepLink(
                "camera_video",
                listOf("صور فيديو", "صور فيديوهات", "record video"),
                { Intent(android.provider.MediaStore.INTENT_ACTION_VIDEO_CAMERA) },
                "فتحت الكاميرا على الفيديو 🎥", "Opening the video camera 🎥"
            ),
            DeepLink(
                "clock_alarms",
                listOf("المنبهات بتاعتي", "منبهاتي", "my alarms", "show alarms"),
                { Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS) },
                "فتحت المنبهات ⏰", "Opening alarms ⏰"
            ),
            DeepLink(
                "clock_timers",
                listOf("المؤقتات بتاعتي", "المؤقتات", "my timers", "show timers"),
                { Intent("android.intent.action.SHOW_TIMERS") },
                "فتحت المؤقتات ⏳", "Opening timers ⏳"
            ),
            DeepLink(
                "gmail_compose",
                listOf("اكتب ميل", "اكتب إيميل", "compose email", "new email"),
                {
                    Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                        putExtra(Intent.EXTRA_SUBJECT, "")
                    }
                },
                "فتحت ميل جديد ✉️", "Opening a new email ✉️"
            ),
            DeepLink(
                "call_log",
                listOf("سجل المكالمات", "المكالمات اللي فاتت", "call log", "recent calls"),
                { Intent(Intent.ACTION_VIEW, Uri.parse("content://call_log/calls")) },
                "فتحت سجل المكالمات 📞", "Opening the call log 📞"
            ),
            DeepLink(
                "contacts_open",
                listOf("جهات الاتصال", "دفتر التليفون", "contacts", "my contacts"),
                { Intent(Intent.ACTION_VIEW, Uri.parse("content://contacts/people/")) },
                "فتحت جهات الاتصال 👤", "Opening contacts 👤"
            ),
            DeepLink(
                "gallery_open",
                listOf("افتح الصور", "معرض الصور", "افتح المعرض", "open gallery", "my photos"),
                { Intent(Intent.ACTION_VIEW, Uri.parse("content://media/external/images/media")) },
                "فتحت الصور 🖼️", "Opening the gallery 🖼️"
            ),
            DeepLink(
                "files_open",
                listOf("افتح الملفات", "مدير الملفات", "open files", "file manager"),
                {
                    Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*")
                },
                "فتحت الملفات 📁", "Opening files 📁"
            ),
            DeepLink(
                "phone_dial",
                listOf("لوحة الأرقام", "لوحة الاتصال", "افتح الكيبورد بتاع الاتصال", "dial pad", "open dialer"),
                { Intent(Intent.ACTION_DIAL) },
                "فتحت لوحة الأرقام ☎️", "Opening the dial pad ☎️"
            ),
            DeepLink(
                "messages_open",
                listOf("افتح الرسائل", "الرسائل بتاعتي", "open messages", "my messages"),
                { Intent(Intent.ACTION_VIEW, Uri.parse("sms:")) },
                "فتحت الرسائل 💬", "Opening messages 💬"
            )
        )
    }

    /** Returns null when the sentence is not one of the deep links. */
    private fun handleDeepLink(text: String, ar: Boolean): Result? {
        val hit = deepLinks.firstOrNull { link ->
            link.keys.any { key -> text == key || text.contains(key) }
        } ?: return null
        AppLog.add("deeplink", hit.tool)
        return launchIntent(hit.intent(), ar, hit.ar, hit.en)
    }

    /** Deep links that exist, for the diagnostics screen and the report. */
    fun deepLinkTools(): List<String> = deepLinks.map { it.tool }
}
