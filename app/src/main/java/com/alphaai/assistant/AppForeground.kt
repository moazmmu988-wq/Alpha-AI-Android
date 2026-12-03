package com.alphaai.assistant

/**
 * Whether one of the app's own screens is in front.
 *
 * The floating bubble uses this to stay out of its own app: a bubble sitting
 * on top of the chat it opens is noise, not help.
 */
object AppForeground {

    @Volatile
    var visible: Boolean = false
        private set

    private var depth = 0

    @Synchronized
    fun enter() {
        depth++
        visible = depth > 0
    }

    @Synchronized
    fun leave() {
        depth = (depth - 1).coerceAtLeast(0)
        visible = depth > 0
    }
}
