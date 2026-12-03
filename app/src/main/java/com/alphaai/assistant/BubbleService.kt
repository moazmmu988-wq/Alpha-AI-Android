package com.alphaai.assistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * The floating bubble, like Gemini's: an orb over other apps.
 *
 * It lives in a foreground service so Android does not kill it, and it only
 * ever takes touches inside its own circle - everything else passes straight
 * through to the app underneath.
 */
class BubbleService : Service() {

    companion object {
        const val CHANNEL_ID = "alpha_bubble"
        const val NOTIFICATION_ID = 4712

        @Volatile
        var running = false
            private set

        fun canOverlay(context: Context): Boolean =
            runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

        /** The screen that grants "display over other apps" for this app. */
        fun overlaySettingsIntent(context: Context): Intent =
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:${context.packageName}")
            )

        /**
         * Starts the bubble and says whether it worked. A silent no-op is what
         * made him install this build and see no icon at all, so every failure
         * comes back to the caller to be shown in one Arabic line.
         */
        fun ensureStarted(context: Context): Boolean {
            if (!canOverlay(context)) return false
            if (running) return true
            return runCatching {
                ContextCompat.startForegroundService(
                    context, Intent(context, BubbleService::class.java)
                )
                true
            }.getOrElse { e ->
                AppLog.add("bubble", "start failed: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }

        fun start(context: Context) {
            ensureStarted(context)
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, BubbleService::class.java)) }
        }
    }

    private lateinit var windowManager: WindowManager
    private var root: FrameLayout? = null
    private var orb: View? = null
    private var ring: View? = null
    private var ring2: View? = null
    private var closeButton: ImageView? = null
    private var params: WindowManager.LayoutParams? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs

    private var pulseTask: Runnable? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var panel: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * The bubble is a voice surface: opening it puts the assistant in voice
     * mode with the microphone already listening, so he can just talk.
     */
    private fun startVoiceModeIfWanted() {
        runCatching {
            if (Prefs(this).inputMode == "voice") {
                AssistantService.start(this)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        running = true
        createChannel()
        startInForeground()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        addBubble()
        startPulse()
        startVoiceModeIfWanted()
    }

    override fun onDestroy() {
        running = false
        stopPulse()
        runCatching { panel?.let { windowManager.removeView(it) } }
        panel = null
        runCatching { root?.let { windowManager.removeView(it) } }
        root = null
        runCatching { scope.cancel() }
        super.onDestroy()
    }

    // ---------- notification ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "الأيقونة العائمة",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "بيبان طول ما أيقونة Alpha فوق التطبيقات"
            setShowBadge(false)
        }
        runCatching { manager.createNotificationChannel(channel) }
    }

    private fun startInForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, ChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val note = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("أيقونة Alpha فوق التطبيقات")
            .setContentText("دوس عليها تفتح الشات، وضغطة مطولة تسمع على طول.")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openIntent)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, note,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, note)
        }
    }

    // ---------- the bubble ----------

    /** The orb itself. */
    private fun orbSize(): Int = (58 * resources.displayMetrics.density).toInt()

    /**
     * The overlay window: the orb plus room for the rings to breathe.
     *
     * The rings used to sit on the orb's own edge, which read as a stuck
     * outline instead of a pulse. The window is wider than the orb now, so a
     * ring can start a few dp away from it and expand outwards.
     */
    private fun size(): Int = (92 * resources.displayMetrics.density).toInt()

    private fun addBubble() {
        val box = size()
        val container = FrameLayout(this)
        val ringView = View(this).apply {
            background = ContextCompat.getDrawable(this@BubbleService, R.drawable.bg_bubble_ring)
        }
        val orbView = View(this).apply {
            background = ContextCompat.getDrawable(this@BubbleService, R.drawable.bg_bubble_orb)
        }
        val close = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            background = ContextCompat.getDrawable(this@BubbleService, R.drawable.bg_avatar_indigo)
            visibility = View.GONE
        }
        val ring2View = View(this).apply {
            background = ContextCompat.getDrawable(this@BubbleService, R.drawable.bg_bubble_ring)
            alpha = 0f
        }
        val ringSize = (86 * resources.displayMetrics.density).toInt()
        val orbBox = orbSize()
        container.addView(
            ringView,
            FrameLayout.LayoutParams(ringSize, ringSize).apply { gravity = Gravity.CENTER }
        )
        container.addView(
            ring2View,
            FrameLayout.LayoutParams(ringSize, ringSize).apply { gravity = Gravity.CENTER }
        )
        container.addView(
            orbView,
            FrameLayout.LayoutParams(orbBox, orbBox).apply { gravity = Gravity.CENTER }
        )
        val closeSize = (22 * resources.displayMetrics.density).toInt()
        container.addView(
            close,
            FrameLayout.LayoutParams(closeSize, closeSize).apply {
                gravity = Gravity.TOP or Gravity.END
            }
        )
        root = container
        orb = orbView
        ring = ringView
        ring2 = ring2View
        closeButton = close

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val screenWidth = resources.displayMetrics.widthPixels
        val layout = WindowManager.LayoutParams(
            box,
            box,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.bubbleX.coerceIn(0, (screenWidth - box).coerceAtLeast(0))
            y = prefs.bubbleY.coerceIn(0, resources.displayMetrics.heightPixels / 2)
        }
        params = layout
        runCatching { windowManager.addView(container, layout) }

        close.setOnClickListener {
            prefs.bubbleEnabled = false
            stopSelf()
        }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragged = false
        var downAt = 0L

        container.setOnTouchListener { view, event ->
            val current = params ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = current.x
                    startY = current.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragged = false
                    downAt = System.currentTimeMillis()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) {
                        dragged = true
                        closeButton?.visibility = View.VISIBLE
                    }
                    if (dragged) {
                        current.x = (startX + dx).coerceAtLeast(0)
                        current.y = (startY + dy).coerceAtLeast(0)
                        runCatching { windowManager.updateViewLayout(view, current) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val held = System.currentTimeMillis() - downAt
                    if (dragged) {
                        snapToEdge(current)
                        handler.postDelayed({ closeButton?.visibility = View.GONE }, 2500)
                    } else if (held >= 550L) {
                        // Long press: listen right now, from any app
                        VoiceSession.tick(this@BubbleService, 22)
                        VoiceService.start(this@BubbleService)
                        prefs.handsFreeEnabled = true
                    } else {
                        showPanel()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    closeButton?.visibility = View.GONE
                    true
                }

                else -> false
            }
        }
    }

    /** Snaps to the nearest side and remembers where he left it. */
    private fun snapToEdge(current: WindowManager.LayoutParams) {
        val screenWidth = resources.displayMetrics.widthPixels
        val box = size()
        val half = screenWidth / 2
        current.x = if (current.x + box / 2 < half) 0 else (screenWidth - box)
        val view = root
        if (view != null) runCatching { windowManager.updateViewLayout(view, current) }
        prefs.bubbleX = current.x
        prefs.bubbleY = current.y
    }

    private fun openChat() {
        runCatching {
            startActivity(
                Intent(this, ChatActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        }
    }

    // ---------- the compact panel ----------

    /**
     * A small card over whatever app he is in: type or ask, read the answer,
     * and open the full chat only if he wants the history.
     */
    private fun showPanel() {
        if (panel != null) {
            closePanel()
            return
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@BubbleService, R.drawable.bg_card_glass)
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val title = TextView(this).apply {
            text = "Alpha"
            setTextColor(ContextCompat.getColor(this@BubbleService, R.color.text_primary))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(ContextCompat.getColor(this@BubbleService, R.color.text_secondary))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { closePanel() }
        }
        header.addView(title)
        header.addView(close)

        val input = EditText(this).apply {
            hint = "اكتب هنا…"
            isSingleLine = true
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@BubbleService, R.color.text_primary))
        }
        val reply = TextView(this).apply {
            setTextColor(ContextCompat.getColor(this@BubbleService, R.color.text_primary))
            textSize = 13f
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val send = Button(this).apply { text = "ابعت" }
        val full = Button(this).apply { text = "الشات كامل" }
        row.addView(send)
        row.addView(full)

        card.addView(header)
        card.addView(input)
        card.addView(reply)
        card.addView(row)

        send.setOnClickListener {
            val text = input.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) return@setOnClickListener
            input.setText("")
            reply.visibility = View.VISIBLE
            reply.text = "بيفكر…"
            scope.launch {
                val answer = runCatching {
                    AiClient(prefs).chat(
                        listOf(AiClient.ChatTurn("user", text)),
                        AppGuide.IDENTITY_AR
                    )
                }.getOrNull().orEmpty()
                reply.text = answer.ifBlank {
                    "مش قادر أوصل للموديل دلوقتي. افتح الشات الكامل وهتلاقي التفاصيل."
                }
                if (answer.isNotBlank()) {
                    VoiceSession.focusForSpeech(this@BubbleService)
                    VoiceManager.speak(
                        this@BubbleService, answer, Persona.KITTY,
                        Prefs(this@BubbleService).voiceSpeed,
                        Prefs(this@BubbleService).voicePitch
                    )
                }
            }
        }
        full.setOnClickListener {
            closePanel()
            openChat()
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val width = (resources.displayMetrics.widthPixels * 0.92).toInt()
        val layout = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(96)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        panel = card
        runCatching { windowManager.addView(card, layout) }
        input.requestFocus()
    }

    private fun closePanel() {
        val view = panel ?: return
        panel = null
        runCatching { windowManager.removeView(view) }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------- pulse ----------

    private fun startPulse() {
        stopPulse()
        val task = object : Runnable {
            override fun run() {
                val listening = VoiceSession.listening
                val view = root ?: return
                // Stay out of our own app: the bubble over the chat is noise
                view.visibility = if (AppForeground.visible) View.GONE else View.VISIBLE
                val level = if (listening) VoiceSession.level else 0f
                // Two rings, half a cycle apart: a clean ripple that leaves the
                // orb, expands past it and fades out, instead of a line glued
                // to the circle.
                val now = android.os.SystemClock.uptimeMillis()
                val period = 1500f
                val phase1 = (now % period.toLong()) / period
                val phase2 = ((now + (period / 2).toLong()) % period.toLong()) / period
                paintRing(ring, phase1, listening, level)
                paintRing(ring2, phase2, listening, level)
                orb?.alpha = if (listening) 0.9f + level * 0.1f else 1f
                handler.postDelayed(this, 60)
            }
        }
        pulseTask = task
        handler.post(task)
    }

    /** One ring at its point in the cycle: grows outwards, fades as it goes. */
    private fun paintRing(view: View?, phase: Float, listening: Boolean, level: Float) {
        if (view == null) return
        // Not listening, not pulsing: the rings disappear completely and the
        // orb sits still. They come back the moment the mic opens again.
        if (!listening) {
            view.alpha = 0f
            return
        }
        val scale = 0.62f + phase * 0.55f + level * 0.10f
        view.scaleX = scale
        view.scaleY = scale
        view.alpha = (1f - phase) * 0.75f + 0.10f
    }

    private fun stopPulse() {
        pulseTask?.let { handler.removeCallbacks(it) }
        pulseTask = null
    }
}
