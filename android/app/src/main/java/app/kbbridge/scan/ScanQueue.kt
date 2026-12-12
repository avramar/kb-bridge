package app.kbbridge.scan

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Used on the main dispatcher. Wake-ups carry no entries, so STOP can drain the entire queue. */
internal class ScanQueue<T : Any>(private val capacity: Int = 16) {
    private val pending = ArrayDeque<T>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    val ready: kotlinx.coroutines.channels.ReceiveChannel<Unit> = wake
    private val _paused = MutableStateFlow(false)
    val paused = _paused.asStateFlow()

    fun offer(entry: T, isConnected: Boolean, onAccepted: () -> Unit = {}): Boolean {
        if (paused.value || !isConnected || pending.size >= capacity) return false
        pending.addLast(entry)
        onAccepted()
        wake.trySend(Unit)
        return true
    }

    fun resume() { _paused.value = false }
    fun pause() { _paused.value = true }

    fun poll(): T? = pending.removeFirstOrNull()

    fun stop(onCancelled: (T) -> Unit) {
        pause()
        while (pending.isNotEmpty()) onCancelled(pending.removeFirst())
    }
}
