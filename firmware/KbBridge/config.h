#pragma once

// ---- Identity ----
#define KB_DEVICE_NAME   "KB-Bridge"
#define KB_FW_VERSION    "0.1.0"

// ---- BLE pairing passkey (6 digits). Change it before using on site. ----
#define KB_PASSKEY       123456

// ---- Typing defaults (ms). The app can override with CONFIG. ----
#define KB_HOLD_MS       6     // how long a key stays pressed
#define KB_GAP_MS        6     // pause after release before the next key

// ---- Queue size in events (one key press or one delay = one event) ----
#define KB_QUEUE_LEN     2048

// ---- Pins ----
#define KB_BOOT_PIN      0     // BOOT button: hold during typing to abort
// RGB LED: DevKitC-1 v1.0 and most CH343 clones use GPIO48, v1.1 uses GPIO38.
#define KB_RGB_PIN       48
