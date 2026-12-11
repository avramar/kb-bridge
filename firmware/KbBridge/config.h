#pragma once

// ---- Identity ----
#define KB_DEVICE_NAME   "KB-Bridge"   // [web]
#define KB_FW_VERSION    "0.2.0"

// ---- BLE pairing passkey (6 digits). Change it before using on site. ----
#define KB_PASSKEY       123456        // [web]

// Values marked [web] are only factory defaults: it can be changed on the
// setup page (http://192.168.4.1) and is then kept in flash.

// ---- Wi-Fi setup portal ----
// The ESP always starts its own access point "<device name>-XXXX" (last 4 hex digits of the MAC).
// Join it and open http://192.168.4.1 to set up Wi-Fi and the device.
#define KB_AP_PASSWORD    "12345678"   // [web] WPA2: 8..63 characters. Change it on the setup page.
#define KB_MDNS_HOST      "kb-bridge"  // fallback host name (normally derived from the device name)

// ---- LED ----
#define KB_LED_PCT       25    // [web] brightness 0..100

// ---- Typing defaults (ms). The app can override with CONFIG. ----
#define KB_HOLD_MS       6     // [web] how long a key stays pressed
#define KB_GAP_MS        6     // [web] pause after release before the next key

// ---- Queue size in events (one key press or one delay = one event) ----
#define KB_QUEUE_LEN     2048

// ---- Pins ----
#define KB_BOOT_PIN      0     // BOOT button: hold during typing to abort
// RGB LED: DevKitC-1 v1.0 and most CH343 clones use GPIO48, v1.1 uses GPIO38.
#define KB_RGB_PIN       48
