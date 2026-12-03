package com.alphaai.assistant

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque

/**
 * Reading and driving whatever is on the screen, through the accessibility
 * service.
 *
 * The model cannot see the phone, so every action here starts by reading the
 * current window again: acting on a tree captured two turns ago is how phone
 * automation becomes flaky. Each call returns the new screen as text, so the
 * model can verify what its own action did inside the same turn.
 */
object ScreenReader {

    private const val MAX_NODES = 400
    private const val MAX_LINES = 60

    /** The window as compact text: text, id, flags and bounds per node. */
    fun snapshot(maxChars: Int = 3200): String {
        val root = AccessibilityController.service?.rootInActiveWindow
            ?: return "مش قادر أقرا الشاشة: خدمة الوصول مش متاحة."
        return runCatching { render(root, maxChars) }
            .getOrElse { "حصلت مشكلة وأنا بقرا الشاشة 🙏" }
    }

    private fun render(root: AccessibilityNodeInfo, maxChars: Int): String {
        val out = StringBuilder()
        val seen = HashSet<String>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES && out.length < maxChars) {
            val (node, depth) = queue.removeFirst()
            visited++
            runCatching {
                if (node.isVisibleToUser) {
                    val label = (node.text?.toString() ?: node.contentDescription?.toString())
                        ?.trim().orEmpty()
                    val id = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
                    val flags = buildString {
                        if (node.isClickable) append("click ")
                        if (node.isEditable) append("edit ")
                        if (node.isScrollable) append("scroll ")
                        if (node.isCheckable) append(if (node.isChecked) "checked " else "unchecked ")
                    }
                    if (label.isNotEmpty() || id.isNotEmpty()) {
                        val key = "$label|$id"
                        if (seen.add(key)) {
                            val b = android.graphics.Rect()
                            node.getBoundsInScreen(b)
                            out.append("  ".repeat(depth.coerceAtMost(3)))
                            if (label.isNotEmpty()) out.append('"').append(label.take(120)).append('"')
                            if (id.isNotEmpty()) out.append(" id=").append(id)
                            if (flags.isNotEmpty()) out.append(' ').append(flags.trim())
                            out.append(" [").append(b.left).append(',').append(b.top)
                                .append(']').append('\n')
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it to depth + 1) }
                }
            }
        }
        if (out.isEmpty()) return "الشاشة مفيهاش نص مقروء."
        val lines = out.lines().take(MAX_LINES)
        val text = lines.joinToString("\n")
        return if (text.length > maxChars) text.take(maxChars) + "\n…" else text
    }

    /** First visible node whose text, description or id matches [needle]. */
    private fun find(needle: String, editableOnly: Boolean = false): AccessibilityNodeInfo? {
        val root = AccessibilityController.service?.rootInActiveWindow ?: return null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        val want = normalize(needle)
        if (want.isBlank()) return null
        while (q.isNotEmpty() && visited < MAX_NODES) {
            val node = q.removeFirst()
            visited++
            val hit = runCatching {
                if (editableOnly && !node.isEditable) false
                else {
                    val label = normalize(
                        (node.text?.toString() ?: node.contentDescription?.toString()).orEmpty()
                    )
                    val id = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
                    (label.isNotEmpty() && label.contains(want)) ||
                        (id.isNotEmpty() && normalize(id).contains(want))
                }
            }.getOrDefault(false)
            if (hit) return node
            runCatching {
                for (i in 0 until node.childCount) node.getChild(i)?.let { q.add(it) }
            }
        }
        return null
    }

    /** The node itself if clickable, otherwise its closest clickable parent. */
    private fun clickableFrom(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = node
        var hops = 0
        while (cur != null && hops < 5) {
            if (runCatching { cur!!.isClickable }.getOrDefault(false)) return cur
            cur = runCatching { cur!!.parent }.getOrNull()
            hops++
        }
        return null
    }

    fun tap(target: String): String {
        val node = clickableFrom(find(target))
            ?: return "مفيش حاجة على الشاشة اسمها \"$target\". اقرا الشاشة تاني."
        val ok = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            .getOrDefault(false)
        return if (ok) "دوست على \"$target\".\n\nالشاشة دلوقتي:\n" + snapshot()
        else "مقدرتش أدوس على \"$target\" 🙏"
    }

    fun tapAt(x: Int, y: Int): String {
        val ok = AccessibilityController.tap(x.toFloat(), y.toFloat())
        return if (ok) "دوست في ($x,$y).\n\nالشاشة دلوقتي:\n" + snapshot()
        else "مقدرتش أدوس في المكان ده 🙏"
    }

    fun typeInto(text: String, target: String?, clearFirst: Boolean): String {
        val field = if (target.isNullOrBlank()) {
            findFocusedEditable()
        } else {
            find(target, editableOnly = true) ?: findFocusedEditable()
        } ?: return "مفيش خانة كتابة على الشاشة. افتح الخانة الأول."
        runCatching { field.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        if (clearFirst) {
            runCatching {
                field.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, ""
                        )
                    }
                )
            }
        }
        val ok = runCatching {
            field.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
                    )
                }
            )
        }.getOrDefault(false)
        return if (ok) "كتبت \"${text.take(60)}\".\n\nالشاشة دلوقتي:\n" + snapshot()
        else "مقدرتش أكتب في الخانة 🙏"
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        val root = AccessibilityController.service?.rootInActiveWindow ?: return null
        return runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            .getOrNull()?.takeIf { it.isEditable }
    }

    fun scroll(forward: Boolean): String {
        val root = AccessibilityController.service?.rootInActiveWindow
            ?: return "مش قادر أعمل سكرول: خدمة الوصول مش متاحة."
        var scrollable: AccessibilityNodeInfo? = null
        runCatching {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            while (q.isNotEmpty() && visited < MAX_NODES && scrollable == null) {
                val n = q.removeFirst()
                visited++
                if (n.isScrollable && n.isVisibleToUser) scrollable = n
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val ok = (runCatching { scrollable?.performAction(action) }.getOrNull() ?: false) ||
            AccessibilityController.scroll(forward)
        return if (ok) "عملت سكرول.\n\nالشاشة دلوقتي:\n" + snapshot()
        else "الشاشة دي مفيهاش حاجة تتزحلق 🙏"
    }

    /** Waits for [text] to appear, re-reading the tree each time. */
    fun waitFor(text: String, timeoutMs: Long): String {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (find(text) != null) return "ظهر \"$text\" على الشاشة.\n\n" + snapshot()
            runCatching { Thread.sleep(400) }
        }
        return "استنيت \"$text\" ومظهرش. الشاشة اللي قدامي:\n" + snapshot()
    }

    /** Shared normalisation so "الواتس" matches "واتساب". */
    private fun normalize(text: String): String {
        var t = text.lowercase()
            .replace(Regex("[\\u064B-\\u0652]"), "")
            .replace("\u0640", "")
            .replace('\u0623', '\u0627').replace('\u0625', '\u0627').replace('\u0622', '\u0627')
            .replace('\u0649', '\u064A').replace('\u0629', '\u0647')
            .replace(Regex("[^\\p{L}\\p{N}]+"), "")
        if (t.length > 3 && t.startsWith("ال")) t = t.substring(2)
        return t
    }

    /** True when the window is readable right now (used before acting). */
    fun available(context: Context): Boolean = AccessibilityController.canAct(context)
}
