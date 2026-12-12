package app.kbbridge.protocol

import java.util.UUID

/** One thing for the ESP to do: press a key (with modifiers) or wait. */
sealed interface Event {
    data class Key(val mod: Int, val key: Int) : Event
    data class Delay(val ms: Int) : Event
}

object Mod {
    const val CTRL = 0x01
    const val SHIFT = 0x02
    const val ALT = 0x04
    const val WIN = 0x08
    const val ALTGR = 0x40
}

object HidKey {
    const val R = 0x15
    const val Y = 0x1C
    const val ENTER = 0x28
    const val ESC = 0x29
    const val TAB = 0x2B
}

/** Frame encoding, see PROTOCOL.md. */
object Proto {
    val SERVICE: UUID = UUID.fromString("6b620001-4b42-4272-6964-67650000aa01")
    val RX: UUID = UUID.fromString("6b620002-4b42-4272-6964-67650000aa01")
    val TX: UUID = UUID.fromString("6b620003-4b42-4272-6964-67650000aa01")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val F_KEYS = 0x01
    const val F_DELAY = 0x03
    const val F_CONFIG = 0x04
    const val F_ABORT = 0x05
    const val F_PING = 0x06
    const val F_CLEAR = 0x07
    const val F_STATUS = 0x80

    fun keys(keys: List<Event.Key>): ByteArray {
        val b = ByteArray(1 + keys.size * 2)
        b[0] = F_KEYS.toByte()
        keys.forEachIndexed { i, k ->
            b[1 + 2 * i] = k.mod.toByte()
            b[2 + 2 * i] = k.key.toByte()
        }
        return b
    }

    fun delay(ms: Int): ByteArray {
        val v = ms.coerceIn(0, 65535)
        return byteArrayOf(F_DELAY.toByte(), (v and 0xFF).toByte(), (v shr 8).toByte())
    }

    /** [rollover]: firmware >= 0.2.1 sends a different next key without a release in between. */
    fun config(holdMs: Int, gapMs: Int, rollover: Boolean = false) =
        byteArrayOf(
            F_CONFIG.toByte(), holdMs.coerceIn(1, 100).toByte(), gapMs.coerceIn(0, 200).toByte(),
            (if (rollover) 0x01 else 0x00).toByte(),
        )

    fun abort() = byteArrayOf(F_ABORT.toByte())
    fun ping() = byteArrayOf(F_PING.toByte())
    fun clearFlags() = byteArrayOf(F_CLEAR.toByte())
}

data class DeviceStatus(
    val proto: Int,
    val flags: Int,
    val free: Int,
    val capacity: Int,
    val typed: Long,
    val receivedAt: Long = System.currentTimeMillis(),
    val notificationId: Long = 0,
) {
    val usbConnected get() = flags and 1 != 0
    val typing get() = flags and 2 != 0
    val aborted get() = flags and 4 != 0
    val overflow get() = flags and 8 != 0
    val encrypted get() = flags and 16 != 0

    companion object {
        fun parse(b: ByteArray): DeviceStatus? {
            if (b.size < 11 || (b[0].toInt() and 0xFF) != Proto.F_STATUS) return null
            fun u8(i: Int) = b[i].toInt() and 0xFF
            return DeviceStatus(
                proto = u8(1),
                flags = u8(2),
                free = u8(3) or (u8(4) shl 8),
                capacity = u8(5) or (u8(6) shl 8),
                typed = (u8(7).toLong()) or (u8(8).toLong() shl 8) or
                        (u8(9).toLong() shl 16) or (u8(10).toLong() shl 24),
            )
        }
    }
}
