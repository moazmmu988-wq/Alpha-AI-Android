package com.alphaai.assistant

/**
 * One mic, one owner.
 *
 * Three places can open the recognizer: the background service, the chat
 * screen and the voice service. Two of them listening at once produces
 * exactly the kind of failure that is hard to explain to a user: the second
 * start silences the first, or the mic stays open after both think they
 * stopped. This is the single lease they all take.
 *
 * The lease expires on its own, so a path that dies without releasing (an
 * activity killed mid-listening, a service torn down by the system) cannot
 * block the mic forever.
 */
object MicOwner {

    private const val TTL_MS = 120_000L

    @Volatile
    private var owner: String? = null

    @Volatile
    private var at = 0L

    /** True when this caller may open the mic now. */
    @Synchronized
    fun acquire(who: String): Boolean {
        val now = System.currentTimeMillis()
        val current = owner
        val expired = now - at > TTL_MS
        if (current != null && current != who && !expired) {
            AppLog.add("mic", "$who refused: $current is listening")
            return false
        }
        if (current != null && current != who) {
            AppLog.add("mic", "lease of $current expired, $who takes it")
        }
        owner = who
        at = now
        return true
    }

    @Synchronized
    fun release(who: String) {
        if (owner == who) {
            owner = null
            at = 0L
        }
    }

    fun holder(): String? = owner
}
