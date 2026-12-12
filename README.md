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
- Partition Scheme: **Minimal SPIFFS (1.9MB APP with OTA)** (Wi-Fi + BLE do not fit the default 1.2MB)

Change the pairing passkey in `firmware/KbBridge/config.h` (default `123456`).

## Wi-Fi setup

At power-up the ESP always starts its own Wi-Fi network **`KB-Bridge-XXXX`**
(last 4 hex digits of its MAC). Default password `12345678`: change it under **Device** on the setup page.
Join it and open **http://192.168.4.1** (most phones open it by themselves) to:

- see the status (phone, PC, Wi-Fi);
- pick a nearby network, enter its password, **Save and connect**;
- **Forget** the saved network.

The network is stored in flash and rejoined on every boot (retried every minute if it is
down). Once joined, the same page is also at `http://kb-bridge.local` on that network.

## Use it

1. Plug the ESP's **native USB** port into the target PC (it becomes a keyboard).
2. Open the app → **Find device** → pick `KB-Bridge` → enter the passkey once.
3. Pick the **PC keyboard layout** (FR / IT / US / UK), paste the script, **Send to PC**.
4. **STOP** in the app or holding **BOOT** on the ESP cancels typing and discards queued keystrokes.
   Scanner STOP also clears pending barcodes. Tap **Resume** or **SCAN** to start taking new scans.

Use **Test output** with a text editor focused on the PC to check the Bluetooth-to-USB path with a plain-text sample. It uses the selected keyboard layout and the Safe speed preset.

The Android connection panel shows the scan countdown and the pairing or connection step. **Disconnect** is available even when native USB is unplugged. **Auto reconnect** uses the last successful pairing when the app opens and retries after a Bluetooth interruption. A manual disconnect stops retries for the current session.

**ESP portal** checks the ESP's `kb-bridge.local` name or a local IPv4 address and displays the verified IP. Connect to the ESP hotspot before opening its settings.

**Library** stores scripts, barcodes, and transfer history locally. Open **Import / export** to exchange a JSON backup with KB Bridge Desktop or import and export barcode CSV with `title,value,category,format` columns. Barcodes can be previewed and exported as PNG in Code 128, Code 39, and QR formats. Use **Load in Transfer** to review the saved content before sending.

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
- [x] Script library
- [x] Barcode library and camera scanning
- [ ] RS232 output for older edgers (MAX3232)
