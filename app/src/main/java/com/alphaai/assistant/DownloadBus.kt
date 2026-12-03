package com.alphaai.assistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Shared, observable state of the background DownloadService. The Models
 * and Chat screens collect [state] to show live progress even when the
 * download keeps running after the screen is closed.
 */
object DownloadBus {

    data class State(
        val targetId: String,
        val label: String,
        val bytesDone: Long,
        val bytesTotal: Long,
        val status: Status,
        val error: String? = null,
        /** Live "12.3 MB/s" text while running, empty otherwise. */
        val speedText: String = "",
        /** Live " · ETA 3m" text while running, empty otherwise. */
        val etaText: String = "",
        /** When this state was published - lets collectors ignore stale replays. */
        val publishedAt: Long = System.currentTimeMillis()
    )

    enum class Status { RUNNING, DONE, ERROR, CANCELLED }

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state

    /** Queue of targets waiting while another download runs. */
    private val queue = ArrayDeque<String>()

    @Volatile
    private var cancelRequested = false

    @Volatile
    var runningTarget: String? = null
        private set

    @Synchronized
    fun enqueue(targetId: String): Boolean {
        if (runningTarget == targetId || queue.contains(targetId)) return false
        queue.addLast(targetId)
        return true
    }

    @Synchronized
    fun nextTarget(): String? = queue.removeFirstOrNull()

    @Synchronized
    fun markRunning(targetId: String?) {
        runningTarget = targetId
        cancelRequested = false
    }

    fun requestCancel() {
        cancelRequested = true
    }

    fun isCancelRequested(): Boolean = cancelRequested

    @Synchronized
    fun clearQueue() = queue.clear()

    fun isBusy(): Boolean = runningTarget != null

    fun publish(state: State) {
        _state.value = state
    }
}
