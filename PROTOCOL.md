# KB Bridge protocol v1

The same frames travel over BLE today and over Wi-Fi (WebSocket, binary frames) later.
All multi-byte numbers are little-endian.

## BLE GATT

| Item | UUID | Properties |
|---|---|---|
| Service | `6b620001-4b42-4272-6964-67650000aa01` | |
| RX (app → ESP) | `6b620002-4b42-4272-6964-67650000aa01` | Write (encrypted + authenticated) |
| TX (ESP → app) | `6b620003-4b42-4272-6964-67650000aa01` | Notify |

Pairing uses a 6-digit passkey shown in the ESP's serial log and set in `config.h`
(default `123456`). Only bonded, encrypted connections may write.

## App → ESP frames: `[type u8][payload…]`

| Type | Name | Payload | Effect |
|---|---|---|---|
| `0x01` | KEYS | n × `[mod u8][key u8]` | Each pair = press (mod+key), then release |
| `0x03` | DELAY | `[ms u16]` | Pause the typing queue |
| `0x04` | CONFIG | `[holdMs u8][gapMs u8]([flags u8])` | Key hold time (1–100) and gap between keys (0–200). Optional flags, bit 0 = rollover (fw ≥ 0.2.1): a different next key replaces the held one without a release report |
| `0x05` | ABORT | – | Clear queue, release all keys, raise `aborted` flag |
| `0x06` | PING | – | ESP answers with STATUS |
| `0x07` | CLEAR_FLAGS | – | Reset `aborted` / `overflow` flags |

`mod` is the USB HID modifier byte: `0x01` LCtrl, `0x02` LShift, `0x04` LAlt,
`0x08` LWin, `0x40` RAlt (= AltGr). `key` is the HID usage ID (`0x04` = A …).

A key of `0x00` with a modifier presses only the modifier (rarely needed).
Consecutive pairs with the same modifier keep the modifier held between keys,
so Alt + numpad codes (Alt held while typing 0,1,2,6) work.

## ESP → app: STATUS notify

```
[0x80][proto u8 = 1][flags u8][free u16][capacity u16][typed u32]
```

flags: bit0 USB host connected, bit1 typing, bit2 aborted, bit3 overflow, bit4 link encrypted.

`free` = free event slots in the queue. Each KEYS pair or DELAY uses one slot.
The app must never send more events than `free`. If it does, the ESP drops the
whole queue and sets `overflow` (it never types a partial script).

`typed` counts finished events since boot. A USB report failure cancels the job.
If the owning BLE connection drops, or USB goes offline after being connected,
the ESP discards queued events and latches `aborted`. A new job can still wait for
its first USB connection while BLE remains connected.

During abort cleanup, STATUS keeps both `typing` and the stop flag set. Wait for
`typing` to clear before sending CLEAR_FLAGS. If USB is unavailable during cleanup,
the ESP sends an all-keys-up report when USB returns before typing any new events.

STATUS is sent on PING, on every change of flags, and every ~150 ms while typing.
