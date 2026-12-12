package app.kbbridge

import app.kbbridge.protocol.DeviceStatus
import app.kbbridge.protocol.Event
import app.kbbridge.protocol.Proto
import app.kbbridge.scan.ScanQueue
import app.kbbridge.send.Progress
import app.kbbridge.send.Sender
import app.kbbridge.transport.LinkState
import app.kbbridge.transport.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TypingCancellationTest {
    @Test fun stopClearsQueuedScansAndRequiresResume() = runBlocking {
        val queue = ScanQueue<String>(capacity = 2)
        val link = FakeLink()
        val sender = Sender(link)
        assertTrue(queue.offer("first", isConnected = true))
        assertEquals("first", queue.poll())
        val active = launch { sender.run(keys(10), 6, 6) }
        withTimeout(1000) { link.firstKeys.await() }

        assertTrue(queue.offer("second", isConnected = true))
        assertTrue(queue.offer("third", isConnected = true))
        assertFalse(queue.offer("overflow", isConnected = true))
        val discarded = mutableListOf<String>()
        queue.stop { discarded += it }
        active.cancelAndJoin()

        assertEquals(listOf("second", "third"), discarded)
        assertEquals(1, link.writes.count { it.second == Proto.F_ABORT })
        assertEquals(Progress.Phase.Stopped, sender.progress.value?.phase)
        assertNull(queue.poll())
        assertFalse(queue.offer("still paused", isConnected = true))
        queue.resume()
        assertFalse(queue.offer("offline", isConnected = false))
        assertTrue(queue.offer("new scan", isConnected = true))
        assertEquals("new scan", queue.poll())
    }

    @Test fun inFlightJobCannotWriteToReplacementConnection() = runBlocking {
        val link = FakeLink()
        val sender = Sender(link)
        link.onKeys = { link.replaceConnection() }

        withTimeout(1000) { sender.run(keys(30), 6, 6) }

        assertEquals(listOf(0L), link.writes.filter { it.second == Proto.F_KEYS }.map { it.first })
        assertFalse(link.writes.any { it.first == 1L })
        assertEquals(Progress.Phase.Failed, sender.progress.value?.phase)
        assertEquals("Connection lost", sender.progress.value?.message)
    }

    @Test fun usbLossFailsTheCurrentJobEvenIfHostIsReconnected() = runBlocking {
        val link = FakeLink()
        val sender = Sender(link)
        link.onKeys = {
            link.publish(flags = 4) // USB went offline and the ESP canceled the job.
            link.publish(flags = 5) // USB is back, with the abort flag still latched.
        }

        withTimeout(1000) { sender.run(keys(30), 6, 6) }

        assertEquals(1, link.writes.count { it.second == Proto.F_KEYS })
        assertEquals(Progress.Phase.Failed, sender.progress.value?.phase)
        assertEquals(0, sender.progress.value?.typed)
        assertTrue(link.status.value!!.aborted)
    }

    private fun keys(count: Int) = List(count) { listOf(Event.Key(0, 4)) }

    private class FakeLink : Transport {
        override val kind = "test"
        override val state = MutableStateFlow(LinkState.Connected)
        override val status = MutableStateFlow<DeviceStatus?>(null)
        override val error = MutableStateFlow<String?>(null)
        override val maxFrame = 20
        override var connectionId = 0L
            private set
        private var notification = 0L
        val writes = mutableListOf<Pair<Long, Int>>()
        val firstKeys = CompletableDeferred<Unit>()
        var onKeys: () -> Unit = {}

        fun publish(flags: Int) {
            status.value = DeviceStatus(1, flags, 32, 32, 0, notificationId = ++notification)
        }

        override suspend fun send(frame: ByteArray) {
            val type = frame[0].toInt()
            writes += connectionId to type
            when (type) {
                Proto.F_PING -> publish(status.value?.flags ?: 1)
                Proto.F_KEYS -> {
                    publish(flags = 3)
                    onKeys()
                    firstKeys.complete(Unit)
                }
                Proto.F_ABORT -> publish(flags = 5)
            }
        }

        fun replaceConnection() {
            disconnect()
            state.value = LinkState.Connected
            publish(flags = 1)
        }

        override fun disconnect() {
            connectionId++
            state.value = LinkState.Disconnected
            status.value = null
        }
    }
}
