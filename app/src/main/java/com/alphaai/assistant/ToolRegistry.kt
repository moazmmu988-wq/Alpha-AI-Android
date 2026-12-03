package com.alphaai.assistant

import android.content.Context
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Every phone action the app can perform, declared once as a real tool.
 *
 * One entry carries the JSON schema the model sees, the one-line Arabic
 * description that goes into the system prompt, and the canonical command
 * string the tested [CommandProcessor] already understands. A function call
 * and a typed sentence therefore land in the same code, and adding a tool is
 * one row - not a new branch in three files.
 */
object ToolRegistry {

    /** One worker for device actions: they run in order, never on the UI thread. */
    private val actionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "alpha-action").apply { isDaemon = true }
    }

    /** A stuck accessibility or intent call is abandoned after this long. */
    private const val ACTION_TIMEOUT_SECONDS = 25L

    /** Tools that need the accessibility service to be alive. */
    private val ACCESSIBILITY_TOOLS = setOf(
        "open_notifications", "open_quick_settings", "navigation", "scroll",
        "lock_phone", "type_text", "power_menu", "screenshot",
        "read_screen", "tap", "type_text_in", "scroll_screen", "wait_for_screen",
        "compose_message"
    )

    class Tool(
        val name: String,
        val ar: String,
        val params: JSONObject,
        /** Real-world consequences: the user confirms before it runs. */
        val destructive: Boolean = false,
        /** Screen actions run here instead of going through a command string. */
        val run: ((Context, JSONObject) -> String)? = null,
        /** Canonical command for CommandProcessor. Trailing lambda binds here. */
        val command: (String) -> String
    )

    private fun p(type: String, desc: String, values: List<String>? = null): JSONObject {
        val o = JSONObject().put("type", type).put("description", desc)
        if (values != null) o.put("enum", JSONArray(values))
        return o
    }

    private fun schema(required: List<String>, vararg props: Pair<String, JSONObject>): JSONObject {
        val properties = JSONObject()
        props.forEach { (key, value) -> properties.put(key, value) }
        val out = JSONObject().put("type", "object").put("properties", properties)
        // An empty "required" array is rejected by some providers, and it says
        // nothing anyway: only include it when there is something required.
        if (required.isNotEmpty()) out.put("required", JSONArray(required))
        return out
    }

    private val NO_ARGS = schema(emptyList())

    private val ON_OFF = listOf("on", "off")

    /** In prompt order: what the user can ask for, and nothing else. */
    val ALL: List<Tool> = listOf(
        Tool(
            "open_app", "تفتح تطبيق على الموبايل",
            schema(listOf("app"), "app" to p("string", "اسم التطبيق زي whatsapp أو يوتيوب"))
        ) { "open $it" },

        Tool(
            "read_screen", "تقرا الشاشة اللي قدامك: النصوص والأزرار والخانات",
            NO_ARGS,
            command = { "" },
            run = { _, _ -> ScreenReader.snapshot() }
        ),

        Tool(
            "read_screen_more", "تكمّل قراية الشاشة اللي بعدها لما تكون طويلة",
            NO_ARGS,
            command = { "" },
            run = { _, _ -> ScreenReader.nextChunk() }
        ),

        Tool(
            "tap", "تدوس على حاجة على الشاشة باسمها أو بالنص اللي مكتوب عليها",
            schema(listOf("target"), "target" to p("string", "النص اللي مكتوب على الزرار")),
            command = { "" },
            run = { _, args ->
                val target = args.optString("target")
                // The model cannot press send on its own: the only way past
                // this is the user's approval button, which opens the gate for
                // a moment (SendGate.allowSendTap).
                if (ComposeFlow.isSendTarget(target) && !SendGate.sendTapAllowed) {
                    AppLog.add("send", "tap on send refused: no approval")
                    "مش هدوس على زرار الإرسال لوحدي. الرسالة محتاجة تأكيد المستخدم الأول."
                } else {
                    ScreenReader.tap(target)
                }
            }
        ),

        Tool(
            "type_text_in", "تكتب في خانة على الشاشة",
            schema(
                listOf("text"),
                "text" to p("string", "النص اللي هيتكتب"),
                "target" to p("string", "اسم الخانة أو النص اللي جنبها (اختياري)"),
                "clear" to p("string", "امسح اللي مكتوب الأول: نعم أو لا")
            ),
            command = { "" },
            run = { _, args ->
                val clear = args.optString("clear").contains("نعم") ||
                    args.optString("clear").equals("yes", true) ||
                    args.optString("clear").equals("true", true)
                ScreenReader.typeInto(
                    args.optString("text"),
                    args.optString("target").ifBlank { null },
                    clear
                )
            }
        ),

        Tool(
            "scroll_screen", "تعمل سكرول في الشاشة لفوق أو لتحت",
            schema(
                listOf("direction"),
                "direction" to p("string", "لفوق أو لتحت", listOf("لفوق", "لتحت"))
            ),
            command = { "" },
            run = { _, args ->
                ScreenReader.scroll(args.optString("direction").contains("تحت"))
            }
        ),

        Tool(
            "wait_for_screen", "تستنى لحد ما نص معين يظهر على الشاشة",
            schema(
                listOf("text"),
                "text" to p("string", "النص اللي مستني ظهوره"),
                "seconds" to p("string", "أقصى وقت انتظار بالثواني")
            ),
            command = { "" },
            run = { _, args ->
                val secs = args.optString("seconds").toLongOrNull()?.coerceIn(1, 20) ?: 8
                ScreenReader.waitFor(args.optString("text"), secs * 1000)
            }
        ),

        Tool(
            "compose_message",
            "تفتح محادثة شخص وتكتب الرسالة جواها من غير ما تبعتها",
            schema(
                listOf("app", "chat", "text"),
                "app" to p("string", "اسم التطبيق: واتساب، تلجرام…"),
                "chat" to p("string", "اسم المحادثة أو الشخص"),
                "text" to p("string", "نص الرسالة")
            ),
            command = { "" },
            run = { ctx, args ->
                ComposeFlow.compose(
                    ctx,
                    args.optString("app"),
                    args.optString("chat"),
                    args.optString("text")
                )
            }
        ),

        Tool(
            "send_message",
            "تطلب إذن المستخدم تبعت رسالة كتبتها (مش بتبعت لوحدها)",
            schema(
                listOf("app", "chat", "text"),
                "app" to p("string", "اسم التطبيق"),
                "chat" to p("string", "اسم المحادثة"),
                "text" to p("string", "نص الرسالة")
            ),
            command = { "" },
            run = { _, args ->
                SendGate.park(
                    args.optString("app"),
                    args.optString("chat"),
                    args.optString("text")
                )
            }
        ),

        Tool(
            "show_apps",
            "تفتح شبكة التطبيقات على الشاشة عشان المستخدم يدوس على اللي عايزه",
            NO_ARGS,
            command = { "" },
            run = { _, _ ->
                val open = AppGridSheet.onOpen
                if (open == null) {
                    "مش قادر أفتح شبكة التطبيقات من هنا. افتح الشات وجرب."
                } else {
                    open()
                    "فتحت شبكة التطبيقات. دوس على اللي عايزه."
                }
            }
        ),

        Tool(
            "list_apps", "تجبلك قائمة التطبيقات المتثبتة على الموبايل",
            NO_ARGS
        ) { "قائمة التطبيقات" },

        Tool(
            "call_contact", "تعمل مكالمة لحد من جهات الاتصال",
            schema(listOf("name"), "name" to p("string", "اسم الشخص")),
            destructive = true
        ) { "call $it" },

        Tool(
            "send_whatsapp", "تفتح واتساب على محادثة شخص",
            schema(listOf("name"), "name" to p("string", "اسم الشخص")),
            destructive = true
        ) { "whatsapp $it" },

        Tool(
            "send_sms", "تبعت رسالة نصية",
            schema(
                listOf("name", "message"),
                "name" to p("string", "اسم الشخص"),
                "message" to p("string", "نص الرسالة")
            ),
            destructive = true
        ) { arg -> "ابعت رسالة $arg" },

        Tool(
            "set_alarm", "تظبط منبه على وقت معين",
            schema(listOf("time"), "time" to p("string", "الوقت بنظام 24 ساعة زي 07:30"))
        ) { "set alarm $it" },

        Tool(
            "set_timer", "تشغل مؤقت بعدد دقايق",
            schema(listOf("minutes"), "minutes" to p("integer", "عدد الدقايق"))
        ) { "set timer $it" },

        Tool(
            "set_reminder", "تفكر المستخدم بحاجة بعد شوية",
            schema(listOf("what"), "what" to p("string", "الحاجة اللي يفكرني بيها"))
        ) { "remind me $it" },

        Tool(
            "web_search", "تدور على حاجة على النت",
            schema(listOf("query"), "query" to p("string", "كلمة البحث"))
        ) { "search for $it" },

        Tool(
            "flashlight", "تشغل أو تقفل الكشاف",
            schema(listOf("state"), "state" to p("string", "on أو off", ON_OFF))
        ) { "flashlight $it" },

        Tool(
            "wifi_panel", "تفتح إعدادات الواي فاي",
            NO_ARGS
        ) { "wifi" },

        Tool(
            "bluetooth_panel", "تفتح إعدادات البلوتوث",
            NO_ARGS
        ) { "bluetooth" },

        Tool(
            "volume", "تظبط الصوت",
            schema(
                listOf("level"),
                "level" to p("string", "up أو down أو mute", listOf("up", "down", "mute"))
            )
        ) { arg -> if (arg.equals("mute", true)) "mute" else "volume $arg" },

        Tool(
            "media", "تتحكم في الموسيقى الشغالة",
            schema(
                listOf("action"),
                "action" to p(
                    "string", "play أو pause أو next أو previous",
                    listOf("play", "pause", "next", "previous")
                )
            )
        ) { arg ->
            when (arg.lowercase()) {
                "next" -> "next song"
                "previous" -> "previous song"
                else -> "play music"
            }
        },

        Tool(
            "brightness", "تظبط سطوع الشاشة",
            schema(
                listOf("direction"),
                "direction" to p("string", "up أو down", listOf("up", "down"))
            )
        ) { "brightness $it" },

        Tool(
            "screenshot", "تاخد لقطة شاشة",
            NO_ARGS
        ) { "screenshot" },

        Tool(
            "open_notifications", "تفتح لوحة الإشعارات",
            NO_ARGS
        ) { "open notifications" },

        Tool(
            "open_quick_settings", "تفتح الإعدادات السريعة",
            NO_ARGS
        ) { "quick settings" },

        Tool(
            "navigation", "تتحرك جوه الموبايل: رجوع أو هوم أو التطبيقات المفتوحة",
            schema(
                listOf("target"),
                "target" to p(
                    "string", "back أو home أو recents",
                    listOf("back", "home", "recents")
                )
            )
        ) { arg ->
            when (arg.lowercase()) {
                "home" -> "go home"
                "recents" -> "recent apps"
                else -> "go back"
            }
        },

        Tool(
            "back",
            "ترجع خطوة واحدة لورا جوه التطبيق: من الشات لقائمة المحادثات، ومن القائمة للرئيسية",
            NO_ARGS
        ) { "ارجع" },

        Tool(
            "scroll", "تعمل سكرول لفوق أو لتحت",
            schema(
                listOf("direction"),
                "direction" to p("string", "down أو up", listOf("down", "up"))
            )
        ) { "scroll $it" },

        Tool(
            "lock_phone", "تقفل شاشة الموبايل",
            NO_ARGS,
            destructive = true
        ) { "lock the phone" },

        Tool(
            "type_text", "تكتب نص في المكان اللي المؤشر فيه",
            schema(listOf("text"), "text" to p("string", "النص المطلوب كتابته"))
        ) { "type $it" },

        Tool(
            "device_status", "تقرا حالة الموبايل: البطارية أو المساحة أو الرام أو النت أو الوقت أو التاريخ أو الإصدار",
            schema(
                listOf("what"),
                "what" to p(
                    "string", "battery أو storage أو ram أو network أو time أو date أو version أو clipboard",
                    listOf("battery", "storage", "ram", "network", "time", "date", "version", "clipboard")
                )
            )
        ) { arg ->
            when (arg.lowercase()) {
                "storage" -> "free storage"
                "ram" -> "free ram"
                "network" -> "network status"
                "time" -> "what time"
                "date" -> "what's the date"
                "version" -> "app version"
                "clipboard" -> "read clipboard"
                else -> "battery"
            }
        },

        Tool(
            "airplane", "تشغل أو تقفل وضع الطيران",
            schema(listOf("state"), "state" to p("string", "on أو off", ON_OFF))
        ) { "airplane mode $it" },

        Tool(
            "do_not_disturb", "تشغل أو تقفل وضع عدم الإزعاج",
            schema(listOf("state"), "state" to p("string", "on أو off", ON_OFF))
        ) { "do not disturb $it" },

        Tool(
            "hotspot", "تفتح إعدادات نقطة الاتصال",
            NO_ARGS
        ) { "hotspot" },

        Tool(
            "open_settings", "تفتح إعدادات الموبايل",
            NO_ARGS
        ) { "open settings" },

        Tool(
            "open_camera", "تفتح الكاميرا",
            NO_ARGS
        ) { "open camera" },

        Tool(
            "power_menu", "تفتح قائمة الطاقة (قفل / ريستارت / إطفاء)",
            NO_ARGS,
            destructive = true
        ) { "power menu" },

        Tool(
            "background_listening", "تشغل أو تقفل الاستماع في الخلفية",
            schema(listOf("state"), "state" to p("string", "on أو off", ON_OFF))
        ) { arg -> if (arg.equals("off", true)) "stop background" else "start background" },

        Tool(
            "repeat_last", "تقول الرد الأخير تاني",
            NO_ARGS
        ) { "repeat that" },

        Tool(
            "remember", "تحفظ معلومة عن المستخدم تفتكرها بعدين",
            schema(listOf("fact"), "fact" to p("string", "المعلومة زي: اسمي معاذ"))
        ) { "افتكر ان $it" },

        Tool(
            "forget_all", "تمسح كل اللي فاكره عن المستخدم",
            NO_ARGS,
            destructive = true
        ) { "انسى كل حاجة" },

        // ---- screens he can open by name: Settings, stock apps, camera ----
        Tool("settings_display", "تفتح إعدادات الشاشة", NO_ARGS) { "إعدادات الشاشة" },
        Tool("settings_sound", "تفتح إعدادات الصوت", NO_ARGS) { "إعدادات الصوت" },
        Tool("settings_apps", "تفتح إدارة التطبيقات", NO_ARGS) { "إدارة التطبيقات" },
        Tool("settings_storage", "تفتح إعدادات التخزين", NO_ARGS) { "إعدادات التخزين" },
        Tool("settings_accessibility", "تفتح إعدادات الوصول", NO_ARGS) { "إعدادات الوصول" },
        Tool("settings_location", "تفتح إعدادات الموقع", NO_ARGS) { "إعدادات الموقع" },
        Tool("settings_developer", "تفتح خيارات المطور", NO_ARGS) { "خيارات المطور" },
        Tool("settings_language", "تفتح إعدادات لغة الموبايل", NO_ARGS) { "لغة الموبايل" },
        Tool("settings_battery_saver", "تفتح موفر البطارية", NO_ARGS) { "موفر البطارية" },
        Tool("settings_datetime", "تفتح إعدادات التاريخ والوقت", NO_ARGS) { "تاريخ ووقت الموبايل" },
        Tool("camera_video", "تفتح الكاميرا على تسجيل فيديو", NO_ARGS) { "صور فيديو" },
        Tool("clock_alarms", "تفتح المنبهات المحفوظة", NO_ARGS) { "المنبهات بتاعتي" },
        Tool("clock_timers", "تفتح المؤقتات الشغالة", NO_ARGS) { "المؤقتات بتاعتي" },
        Tool("gmail_compose", "تفتح ميل جديد في تطبيق الإيميل", NO_ARGS) { "اكتب ميل" },
        Tool("call_log", "تفتح سجل المكالمات", NO_ARGS) { "سجل المكالمات" },
        Tool("contacts_open", "تفتح جهات الاتصال", NO_ARGS) { "جهات الاتصال" },
        Tool("gallery_open", "تفتح معرض الصور", NO_ARGS) { "افتح الصور" },
        Tool("files_open", "تفتح مدير الملفات", NO_ARGS) { "افتح الملفات" },
        Tool("phone_dial", "تفتح لوحة الأرقام من غير ما تتصل", NO_ARGS) { "لوحة الأرقام" },
        Tool("messages_open", "تفتح تطبيق الرسائل", NO_ARGS) { "افتح الرسائل" }
    )

    fun byName(name: String): Tool? = ALL.firstOrNull { it.name == name }

    fun isDestructive(name: String): Boolean = byName(name)?.destructive == true

    /** The tools array in the OpenAI-compatible shape every provider accepts. */
    fun schema(): JSONArray {
        val tools = JSONArray()
        ALL.forEach { tool ->
            tools.put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject()
                        .put("name", tool.name)
                        .put("description", tool.ar)
                        .put("parameters", tool.params)
                )
            )
        }
        return tools
    }

    /** The tool list as one line each, for the system prompt. */
    fun promptList(): String = ALL.joinToString("\n") { "- ${it.name}: ${it.ar}" }

    /**
     * Egyptian phrasings mapped to the tool they must trigger. These are the
     * examples the model copies from; they also double as the audit matrix.
     */
    val FEW_SHOTS: List<Pair<String, String>> = listOf(
        "نبهني الساعة 7 الصبح" to "set_alarm",
        "صحيني قبل الفجر بساعة" to "set_alarm",
        "اعملي مؤقت 10 دقايق" to "set_timer",
        "فكرني أتصل بأمي بعد نص ساعة" to "set_reminder",
        "افتح يوتيوب" to "open_app",
        "شغل واتساب" to "open_app",
        "اتصل ببابا" to "call_contact",
        "كلم ماما" to "call_contact",
        "ابعت واتساب لأحمد" to "send_whatsapp",
        "ابعت رسالة لسارة قولها اني جاي" to "send_sms",
        "دور على أسعار البيتكوين" to "web_search",
        "ولع الكشاف" to "flashlight",
        "اقفل الفلاش" to "flashlight",
        "علي الصوت" to "volume",
        "كتم الصوت" to "volume",
        "شغل الأغنية اللي بعدها" to "media",
        "خد سكرين شوت" to "screenshot",
        "نزل تحت" to "scroll",
        "اطلع فوق" to "scroll",
        "البطارية فيها كام" to "device_status",
        "النت شغال" to "device_status",
        "الساعة كام" to "device_status",
        "اقفل الشاشة" to "lock_phone",
        "شغل وضع الطيران" to "airplane",
        "افتح الإشعارات" to "open_notifications",
        "افتكر ان اسمي معاذ" to "remember",
        "كرر" to "repeat_last",
        "شغل الاستماع في الخلفية" to "background_listening"
    )

    /** The arguments of a call, in the order the schema declares them. */
    fun argFor(tool: Tool, args: JSONObject): String {
        val required = tool.params.optJSONArray("required") ?: return ""
        return (0 until required.length())
            .joinToString(" ") { args.optString(required.optString(it)).trim() }
            .trim()
    }

    /** Runs one tool call through the tested command layer. */
    fun run(context: Context, name: String, args: JSONObject): String {
        // A device action talks to the accessibility service and the system UI:
        // it can block for seconds and it must never run on the UI thread, even
        // if a caller forgets. On the UI thread it is handed to a worker with a
        // hard timeout, so a stuck action cannot freeze or kill the app.
        val onUiThread = runCatching { Looper.myLooper() == Looper.getMainLooper() }
            .getOrDefault(false)
        if (!onUiThread) return runBlockingAction(context, name, args)
        val future = runCatching { actionExecutor.submit(Callable { runBlockingAction(context, name, args) }) }
            .getOrNull() ?: return "⚠️ مقدرتش أنفذ الأمر دلوقتي 🙏"
        return try {
            future.get(ACTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            AppLog.add("action", "$name timed out")
            "⚠️ الأمر خد وقت طويل ومكملش. جرب تاني 🙏"
        } catch (e: Throwable) {
            AppLog.add("action", "$name failed off-thread: ${e.javaClass.simpleName}")
            "⚠️ مقدرتش أنفذ الأمر 🙏"
        }
    }

    /** The real action, always on a worker thread, never allowed to throw. */
    private fun runBlockingAction(context: Context, name: String, args: JSONObject): String {
        val tool = byName(name) ?: return "⚠️ أداة مش معروفة: $name"
        // Ask every time, not once at startup: Android turns the service off
        // after a hard kill, and an action that assumes it is there used to be
        // the first step towards the process dying.
        if (name in ACCESSIBILITY_TOOLS && !AccessibilityController.canAct(context)) {
            AppLog.add("action", "$name refused: accessibility service off")
            return "⚠️ " + AccessibilityController.OFF_LINE_AR
        }
        tool.run?.let { runner ->
            CrashLogger.breadcrumb(context, "screen: ${tool.name}")
            AppLog.add("action", "${tool.name} ${args.toString().take(120)}")
            val out = runCatching { runner(context, args) }
                .getOrElse { e ->
                    AppLog.add("action", "${tool.name} failed: ${e.javaClass.simpleName}")
                    "⚠️ مقدرتش أنفذ ${tool.ar} 🙏"
                }
            CrashLogger.clearBreadcrumb(context)
            return out
        }
        val command = runCatching { tool.command(argFor(tool, args)) }.getOrDefault("")
        // A breadcrumb names the exact action if the process dies inside it:
        // a device action must never be a mystery crash.
        CrashLogger.breadcrumb(context, "action: $name $command")
        AppLog.add("action", "$name -> $command")
        return try {
            val result = CommandProcessor(context).process(command)
            AppLog.add("action", "$name handled=${result.handled}")
            CrashLogger.clearBreadcrumb(context)
            if (result.handled) "✅ ${result.reply}" else "⚠️ ${result.reply.ifBlank { tool.ar }}"
        } catch (e: Throwable) {
            // Exception was not enough: an Error here used to close the app.
            AppLog.add("action", "$name failed: ${e.javaClass.simpleName}: ${e.message}")
            CrashLogger.clearBreadcrumb(context)
            "⚠️ مقدرتش أنفذ ${tool.ar} 🙏"
        }
    }

    /** Destructive calls still go through the spoken/dialog confirmation. */
    fun toAction(name: String, args: JSONObject): AlphaEngine.Action? {
        val tool = byName(name) ?: return null
        val arg = argFor(tool, args)
        return when (name) {
            "call_contact" -> AlphaEngine.Action("call", arg)
            "send_whatsapp" -> AlphaEngine.Action("whatsapp", arg)
            "send_sms" -> AlphaEngine.Action("sms", arg)
            "lock_phone" -> AlphaEngine.Action("lock", "")
            "power_menu" -> AlphaEngine.Action("power_menu", "")
            "forget_all" -> AlphaEngine.Action("forget_all", "")
            else -> null
        }
    }
}
