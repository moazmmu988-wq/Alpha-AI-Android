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

    fun process(rawInput: String): Result {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return Result(false, "")
        val ar = isArabic(raw)
        val text = normalizeDigits(raw).lowercase(Locale.US)

        return when {
            matches(text, "what time", "the time", "الساعه", "الساعة", "الوقت") ->
                Result(true, tellTime(ar))

            matches(text, "what's the date", "what is the date", "date today", "today's date", "التاريخ", "النهارده كام", "انهارده كام", "اليوم كام") ->
                Result(true, tellDate(ar))

            matches(text, "flashlight", "torch", "كشاف", "الفلاش", "فلاش", "النور") ->
                handleTorch(raw, ar)

            startsWithAny(text, "open ", "launch ", "start ", "افتح ", "افتحي ", "شغل ", "شغّل ", "شغلي ") ->
                openApp(stripPrefix(text, ar), ar)

            startsWithAny(text, "call ", "dial ", "اتصل ", "اتصلي ", "كلم ", "كلمني ") ->
                callContact(stripPrefix(text, ar), raw, ar)

            matches(text, "alarm", "منبه", "منبّه", "صحيني", "صحّيني", "قومني", "set alarm") ->
                setAlarm(raw, ar)

            matches(text, "timer", "مؤقت", "عداد", "set timer", "set a timer") ->
                setTimer(raw, ar)

            startsWithAny(text, "remind me", "reminder", "فكرني", "فكّرني", "فكريني", "ذكرني", "ذكّرني") ->
                createReminder(raw, ar)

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
        if (!AccessibilityController.isEnabled()) {
            return Result(
                true,
                if (ar) "التحكم ده محتاج تفعّل خدمة Alpha AI في الإعدادات > إمكانية الوصول الأول"
                else "This needs the Alpha AI accessibility service enabled in Settings > Accessibility first"
            )
        }
        val ok = action()
        return Result(
            true,
            if (ok) doneReply
            else if (ar) "مقدرتش أنفذها دلوقتي" else "I couldn't do that right now"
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
            val match = apps.firstOrNull { app ->
                val label = pm.getApplicationLabel(app).toString()
                pm.getLaunchIntentForPackage(app.packageName) != null &&
                    label.lowercase(Locale.US).contains(query.lowercase(Locale.US))
            }
            if (match == null) {
                Result(true, if (ar) "مش لاقي تطبيق اسمه \"$query\" على الموبايل" else "I can't find an app called \"$query\"")
            } else {
                val label = pm.getApplicationLabel(match).toString()
                val intent = pm.getLaunchIntentForPackage(match.packageName)!!
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                Result(true, if (ar) "فتحت $label ✅" else "Opening $label ✅")
            }
        } catch (e: Exception) {
            Result(true, if (ar) "حصلت مشكلة وأنا بفتح التطبيق" else "Something went wrong opening the app")
        }
    }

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
            context.startActivity(intent)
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
            context.startActivity(intent)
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
            context.startActivity(intent)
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
            context.startActivity(intent)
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
                context.startActivity(intent)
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
            context.startActivity(intent)
            Result(true, if (ar) "ببحث عن \"$query\" 🔎" else "Searching for \"$query\" 🔎")
        } catch (e: Exception) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(query)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                Result(true, if (ar) "ببحث عن \"$query\" 🔎" else "Searching for \"$query\" 🔎")
            } catch (e2: Exception) {
                Result(true, if (ar) "مفيش متصفح متاح للبحث" else "No browser available for search")
            }
        }
    }

    private fun openPanel(action: String, reply: String): Result {
        return try {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            Result(true, reply)
        } catch (e: Exception) {
            Result(true, "Couldn't open that panel")
        }
    }

    // ---------- helpers ----------

    private fun dial(number: String) {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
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
}
