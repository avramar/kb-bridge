# KB Bridge

Type PowerShell scripts, text and barcodes into a PC from your phone.

```
[Android app] --BLE--> [ESP32-S3] --native USB (keyboard)--> [target PC]
                          |
                       CH343 UART --> laptop (flashing + debug log)
```

The PC sees an ordinary USB keyboard: no driver, no software on the PC.

## Downloads (built automatically on every push)

- **App:** Releases → `apk-latest` → `KbBridge.apk`
- **Firmware:** Releases → `firmware-latest` → `KbBridge-esp32s3-merged.bin`

## Flash the ESP32-S3

Use the **CH343 / "COM"** USB port (COM17 on the bench PC).

*Browser, no install:* open https://espressif.github.io/esptool-js/, Connect,
pick the CH343 port, flash `KbBridge-esp32s3-merged.bin` at address `0x0`.

*Arduino IDE:* install **esp32 by Espressif** (Boards Manager) and
**NimBLE-Arduino** (Library Manager), open `firmware/KbBridge/KbBridge.ino`, then set
- Board: ESP32S3 Dev Module
- USB Mode: **USB-OTG (TinyUSB)**
- USB CDC On Boot: **Disabled** (log goes to the CH343 port at 115200)

Change the pairing passkey in `firmware/KbBridge/config.h` (default `123456`).

## Use it

1. Plug the ESP's **native USB** port into the target PC (it becomes a keyboard).
2. Open the app → **Find device** → pick `KB-Bridge` → enter the passkey once.
3. Pick the **PC keyboard layout** (FR / IT / US / UK), paste the script, **Send to PC**.
4. **STOP** in the app, or holding **BOOT** on the ESP, aborts typing instantly.

| Mode | What it types | Use for |
|---|---|---|
| Packed PowerShell | a few lines that rebuild the gzip+base64 script and `iex` it | scripts |
| Raw text | exactly what you pasted | commands, notepad, barcodes |

"Open PowerShell first" sends Win+R → `powershell` → Enter before the script.

LED: blue blink = waiting for phone, green = connected, orange = typing,
purple blink = PC not connected, red = stopped (clear it from the app).

## Layout notes

Layout tables live in `tools/gen_layouts.py` (source of truth) and are generated into
`android/app/src/main/assets/layouts.json`. Characters missing from a layout are typed with
Alt+numpad codes (needs NumLock on): `~` and `` ` `` on Italian.

## Repository

| Path | What |
|---|---|
| `PROTOCOL.md` | Frame format shared by firmware and app |
| `firmware/KbBridge/` | ESP32-S3 Arduino sketch |
| `android/` | Kotlin + Jetpack Compose app |
| `tools/gen_layouts.py` | Keyboard layout generator |

## Roadmap

- [x] v0.1: BLE, USB keyboard, FR/IT/US/UK, packed and raw modes, STOP
- [ ] Wi-Fi (hotspot + home network) with a browser page for sending from a laptop
- [ ] Script library
- [ ] Barcode screen (Code 39) with camera scanning
- [ ] RS232 output for older edgers (MAX3232)
