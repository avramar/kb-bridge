package app.kbbridge.send

import app.kbbridge.protocol.DeviceStatus
import app.kbbridge.protocol.Event
import app.kbbridge.protocol.Proto
import app.kbbridge.transport.Transport
import app.kbbridge.transport.LinkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** A job is a list of units; a unit is never split across two writes. */
typealias KeyUnit = List<Event>

data class Progress(
    val total: Int,
    val sent: Int,
    val typed: Int,
    val phase: Phase,
    val message: String? = null,
) {
    enum class Phase { Starting, Typing, WaitingForPc, Done, Stopped, Failed }
    val fraction get() = if (total == 0) 0f else typed.toFloat() / total
}

/**
 * Streams a job to the ESP without ever overrunning its queue.
 *
 * The app tracks: sent (events written this job) and typed (events the ESP
 * reports finished). Queue use can never be more than sent - typed, so
 * capacity - (sent - typed) is a safe lower bound for free space.
 */
class Sender(private val link: Transport) {

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress

    suspend fun run(units: List<KeyUnit>, holdMs: Int, gapMs: Int, rollover: Boolean = false) {
        val total = units.sumOf { it.size }
        val connection = link.connectionId
        _progress.value = Progress(total, 0, 0, Progress.Phase.Starting)
        fun checkConnection() {
            if (!connected(connection)) throw IOException("Connection lost")
        }
        suspend fun send(frame: ByteArray) {
            checkConnection()
            link.send(frame)
        }
        try {
            // A reconnect may finish before the ESP has finished canceling the old job.
            val first = withTimeoutOrNull(3000) {
                var status = freshStatus(::send)
                while (status.aborted || status.overflow) {
                    if (!status.typing) send(Proto.clearFlags())
                    delay(40)
                    status = freshStatus(::send)
                }
                status
            } ?: throw IOException("No ready status from the ESP")
            checkConnection()
            if (first.typing) throw IOException("The ESP is still typing a previous job")
            send(Proto.config(holdMs, gapMs, rollover))
            val startTyped = first.typed
            val capacity = first.capacity
            var sent = 0

            fun typedNow(s: DeviceStatus?) = ((s?.typed ?: startTyped) - startTyped).toInt()

            for (frame in frames(units, link.maxFrame)) {
                val n = frame.second
                // wait for room
                while (true) {
                    checkConnection()
                    val s = link.status.value
                    checkFlags(s)
                    val typed = typedNow(s)
                    val freeLowerBound = capacity - (sent - typed) - SAFETY
                    report(total, sent, typed, s)
                    if (freeLowerBound >= n) break
                    delay(40)
                    if (s == null || System.currentTimeMillis() - s.receivedAt > 1000) send(Proto.ping())
                }
                send(frame.first)
                sent += n
                report(total, sent, typedNow(link.status.value), link.status.value)
            }

            // wait until everything has been typed
            while (true) {
                checkConnection()
                val s = link.status.value
                checkFlags(s)
                val typed = typedNow(s)
                report(total, sent, typed, s)
                if (typed >= total && s != null && !s.typing) break
                delay(100)
                if (s == null || System.currentTimeMillis() - s.receivedAt > 1000) send(Proto.ping())
            }
            _progress.value = Progress(total, sent, total, Progress.Phase.Done)
        } catch (e: CancellationException) {
            val stopped = abort(connection)
            _progress.value = _progress.value?.copy(
                phase = if (stopped) Progress.Phase.Stopped else Progress.Phase.Failed,
                message = if (stopped) "Stopped" else "Stop could not be confirmed",
            )
            throw e
        } catch (e: Exception) {
            abort(connection)
            _progress.value = (_progress.value ?: Progress(total, 0, 0, Progress.Phase.Failed))
                .copy(phase = Progress.Phase.Failed, message = e.message ?: e.toString())
        }
    }

    fun clear() { _progress.value = null }

    private fun report(total: Int, sent: Int, typed: Int, s: DeviceStatus?) {
        val phase = if (s != null && !s.usbConnected) Progress.Phase.WaitingForPc else Progress.Phase.Typing
        _progress.value = Progress(total, sent, typed.coerceIn(0, total), phase)
    }

    private fun checkFlags(s: DeviceStatus?) {
        if (s == null) return
        if (s.overflow) throw IOException("ESP buffer overflow, job cancelled")
        if (s.aborted) throw IOException("Typing stopped on the ESP")
    }

    private fun connected(connection: Long) =
        link.connectionId == connection && link.state.value == LinkState.Connected

    private suspend fun abort(connection: Long): Boolean = withContext(NonCancellable) {
        if (!connected(connection)) return@withContext false
        val stopped = runCatching {
            val previous = link.status.value
            link.send(Proto.abort())
            withTimeout(2000) {
                link.status.first {
                    !connected(connection) || (it != null && it !== previous && it.aborted && !it.typing)
                }
            }
            connected(connection)
        }.getOrDefault(false)
        if (!stopped && connected(connection)) link.disconnect()
        stopped
    }

    private suspend fun freshStatus(send: suspend (ByteArray) -> Unit): DeviceStatus {
        val previous = link.status.value
        send(Proto.ping())
        return link.status.first { it != null && it !== previous }!!
    }

    companion object {
        private const val SAFETY = 8

        /** Packs units into frames that fit [maxFrame] bytes. Returns (frame, eventCount). */
        fun frames(units: List<KeyUnit>, maxFrame: Int): List<Pair<ByteArray, Int>> {
            val maxKeys = (maxFrame - 1) / 2
            val out = ArrayList<Pair<ByteArray, Int>>()
            val keys = ArrayList<Event.Key>()
            fun flush() {
                if (keys.isNotEmpty()) {
                    out += Proto.keys(keys) to keys.size
                    keys.clear()
                }
            }
            for (u in units) {
                if (u.any { it is Event.Delay }) {
                    flush()
                    for (e in u) when (e) {
                        is Event.Delay -> out += Proto.delay(e.ms) to 1
                        is Event.Key -> { keys += e; flush() }
                    }
                    continue
                }
                @Suppress("UNCHECKED_CAST")
                val k = u as List<Event.Key>
                if (keys.size + k.size > maxKeys) flush()
                keys += k
            }
            flush()
            return out
        }
    }
}
