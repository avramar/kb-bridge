package app.kbbridge.transport

import app.kbbridge.protocol.DeviceStatus
import kotlinx.coroutines.flow.StateFlow

enum class LinkState { Disconnected, Connecting, Pairing, Connected }

/**
 * A link to the ESP. BLE today; Wi-Fi (WebSocket) will implement the same
 * interface so the sender and UI never care which one is in use.
 */
interface Transport {
    val kind: String
    val state: StateFlow<LinkState>
    val status: StateFlow<DeviceStatus?>
    val error: StateFlow<String?>
    val connectionId: Long

    /** Largest frame that fits in one write. */
    val maxFrame: Int

    /** Sends one frame and returns when the ESP has accepted it. */
    suspend fun send(frame: ByteArray)

    fun disconnect()
}
