/*
  KB Bridge firmware v0.2 for ESP32-S3
  ------------------------------------
  Phone --BLE--> ESP32-S3 --native USB (HID keyboard)--> target PC

  Arduino IDE settings (Tools menu):
    Board:            ESP32S3 Dev Module   (esp32 by Espressif, core 3.x)
    USB Mode:         USB-OTG (TinyUSB)
    USB CDC On Boot:  Disabled            (Serial log goes to the CH343 / UART port)
    Upload Mode:      UART0 / Hardware CDC
  Library: NimBLE-Arduino by h2zero, version 2.x (Library Manager)

  Wiring: flash and watch logs through the CH343 ("COM") port.
          Plug the native USB ("USB") port into the target PC.

  Wi-Fi: the ESP always starts the setup network KB-Bridge-XXXX (password in config.h);
         open http://192.168.4.1 to make it join your Wi-Fi network.

  Protocol: see PROTOCOL.md in the repository root.
*/
#include <Arduino.h>
#include <NimBLEDevice.h>
#include "USB.h"
#include "USBHIDKeyboard.h"
#include "config.h"
#include "WifiPortal.h"
#include "Settings.h"

#if ARDUINO_USB_MODE
#error "Set Tools > USB Mode to 'USB-OTG (TinyUSB)'"
#endif

// ---------------- protocol ----------------
static const char* SVC_UUID = "6b620001-4b42-4272-6964-67650000aa01";
static const char* RX_UUID  = "6b620002-4b42-4272-6964-67650000aa01";
static const char* TX_UUID  = "6b620003-4b42-4272-6964-67650000aa01";

enum : uint8_t {
  F_KEYS = 0x01, F_DELAY = 0x03, F_CONFIG = 0x04, F_ABORT = 0x05,
  F_PING = 0x06, F_CLEAR = 0x07, F_STATUS = 0x80
};
enum : uint8_t {
  FL_USB = 1, FL_TYPING = 2, FL_ABORTED = 4, FL_OVERFLOW = 8, FL_ENCRYPTED = 16
};
static const uint8_t PROTO_VERSION = 1;

// ---------------- typing queue ----------------
enum : uint8_t { EV_KEY = 1, EV_DELAY = 2 };
struct Ev { uint8_t type; uint8_t mod; uint8_t key; uint8_t pad; uint16_t ms; };

static QueueHandle_t q;
static USBHIDKeyboard Keyboard;

static volatile bool usbOn = false;
static volatile bool bleConnected = false;
static volatile bool bleEncrypted = false;
static volatile bool abortReq = false;
static volatile bool pingReq = false;
static volatile bool aborted = false;
static volatile bool overflow = false;
static volatile uint8_t holdMs = KB_HOLD_MS;
static volatile uint8_t gapMs = KB_GAP_MS;
static volatile uint32_t typed = 0;

enum TypeState { T_IDLE, T_PRESSED, T_GAP, T_DELAY };
static TypeState tstate = T_IDLE;
static uint32_t tUntil = 0;
static uint8_t curMod = 0;

static NimBLECharacteristic* txChar = nullptr;

// ---------------- USB ----------------
static void sendKeys(uint8_t mod, uint8_t key) {
  KeyReport r = {};
  r.modifiers = mod;
  r.keys[0] = key;
  Keyboard.sendReport(&r);
}

static void releaseAll() { sendKeys(0, 0); curMod = 0; }

static void usbEvent(void*, esp_event_base_t base, int32_t id, void*) {
  if (base != ARDUINO_USB_EVENTS) return;
  switch (id) {
    case ARDUINO_USB_STARTED_EVENT:
    case ARDUINO_USB_RESUME_EVENT:  usbOn = true;  break;
    case ARDUINO_USB_STOPPED_EVENT:
    case ARDUINO_USB_SUSPEND_EVENT: usbOn = false; break;
  }
}

// ---------------- BLE ----------------
static void rejectAll(const char* why) {
  Serial.printf("[q] %s -> dropping queue\n", why);
  abortReq = true;
}

class RxCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& ci) override {
    NimBLEAttValue v = c->getValue();
    const uint8_t* d = v.data();
    size_t n = v.length();
    if (n == 0) return;
    switch (d[0]) {
      case F_KEYS: {
        if (aborted || overflow) return;          // stale data from a cancelled job
        size_t pairs = (n - 1) / 2;
        if (uxQueueSpacesAvailable(q) < pairs) { overflow = true; rejectAll("overflow"); return; }
        for (size_t i = 0; i < pairs; i++) {
          Ev e = { EV_KEY, d[1 + 2 * i], d[2 + 2 * i], 0, 0 };
          xQueueSend(q, &e, 0);
        }
        break;
      }
      case F_DELAY: {
        if (aborted || overflow || n < 3) return;
        if (uxQueueSpacesAvailable(q) < 1) { overflow = true; rejectAll("overflow"); return; }
        Ev e = { EV_DELAY, 0, 0, 0, (uint16_t)(d[1] | (d[2] << 8)) };
        xQueueSend(q, &e, 0);
        break;
      }
      case F_CONFIG:
        if (n >= 3) {
          holdMs = constrain(d[1], 2, 100);
          gapMs = constrain(d[2], 0, 200);
          Serial.printf("[cfg] hold=%u gap=%u\n", holdMs, gapMs);
        }
        pingReq = true;
        break;
      case F_ABORT:
        aborted = true;
        abortReq = true;
        break;
      case F_PING:
        pingReq = true;
        break;
      case F_CLEAR:
        aborted = false;
        overflow = false;
        pingReq = true;
        break;
    }
  }
};

class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* s, NimBLEConnInfo& ci) override {
    if (s->getConnectedCount() > 1) {              // one sender at a time
      Serial.println("[ble] second client refused");
      s->disconnect(ci.getConnHandle());
      return;
    }
    bleConnected = true;
    bleEncrypted = false;
    Serial.printf("[ble] connected %s\n", ci.getAddress().toString().c_str());
  }
  void onDisconnect(NimBLEServer* s, NimBLEConnInfo& ci, int reason) override {
    if (s->getConnectedCount() == 0) {
      bleConnected = false;
      bleEncrypted = false;
    }
    Serial.printf("[ble] disconnected (reason %d)\n", reason);
    NimBLEDevice::startAdvertising();
  }
  uint32_t onPassKeyDisplay() override {
    Serial.printf("[ble] pairing passkey: %06u\n", (unsigned)kbSettings.passkey);
    return kbSettings.passkey;
  }
  void onAuthenticationComplete(NimBLEConnInfo& ci) override {
    bleEncrypted = ci.isEncrypted() && ci.isAuthenticated();
    Serial.printf("[ble] auth complete, encrypted=%d bonded=%d\n", ci.isEncrypted(), ci.isBonded());
    pingReq = true;
  }
};

static uint8_t flags() {
  uint8_t f = 0;
  if (usbOn) f |= FL_USB;
  if (tstate != T_IDLE || uxQueueMessagesWaiting(q) > 0) f |= FL_TYPING;
  if (aborted) f |= FL_ABORTED;
  if (overflow) f |= FL_OVERFLOW;
  if (bleEncrypted) f |= FL_ENCRYPTED;
  return f;
}

static void sendStatus() {
  if (!txChar || !bleConnected) return;
  uint16_t freeSlots = uxQueueSpacesAvailable(q);
  uint16_t cap = KB_QUEUE_LEN;
  uint32_t t = typed;
  uint8_t b[11] = {
    F_STATUS, PROTO_VERSION, flags(),
    (uint8_t)freeSlots, (uint8_t)(freeSlots >> 8),
    (uint8_t)cap, (uint8_t)(cap >> 8),
    (uint8_t)t, (uint8_t)(t >> 8), (uint8_t)(t >> 16), (uint8_t)(t >> 24)
  };
  txChar->setValue(b, sizeof(b));
  txChar->notify();
}

static void setupBle() {
  NimBLEDevice::init(kbSettings.name.c_str());
  NimBLEDevice::setPower(9);
  NimBLEDevice::setSecurityAuth(true, true, true);          // bond, MITM, secure connections
  NimBLEDevice::setSecurityPasskey(kbSettings.passkey);
  NimBLEDevice::setSecurityIOCap(BLE_HS_IO_DISPLAY_ONLY);    // phone asks for the passkey

  NimBLEServer* srv = NimBLEDevice::createServer();
  srv->setCallbacks(new ServerCallbacks());
  NimBLEService* svc = srv->createService(SVC_UUID);
  NimBLECharacteristic* rx = svc->createCharacteristic(
      RX_UUID, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_ENC | NIMBLE_PROPERTY::WRITE_AUTHEN);
  rx->setCallbacks(new RxCallbacks());
  txChar = svc->createCharacteristic(TX_UUID, NIMBLE_PROPERTY::NOTIFY);
  // NimBLE 2.x starts services together with the server (on advertising start)

  // 128-bit UUID in the advertisement, name in the scan response (keeps both under 31 bytes)
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  NimBLEAdvertisementData advData, scanData;
  advData.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  advData.addServiceUUID(NimBLEUUID(SVC_UUID));
  scanData.setName(kbSettings.name.c_str());
  adv->setAdvertisementData(advData);
  adv->setScanResponseData(scanData);
  adv->start();
  Serial.printf("[ble] advertising as %s\n", kbSettings.name.c_str());
}

// ---------------- LED ----------------
static void led(uint8_t r, uint8_t g, uint8_t b) {
  static uint32_t last = 0xFFFFFFFF;
  uint32_t v = (r << 16) | (g << 8) | b;
  if (v == last) return;
  last = v;
  // pattern levels are written for the default 25 %; scale to the configured brightness
  auto sc = [](uint8_t c) { return (uint8_t)min(255, (int)c * kbSettings.ledPct / 25); };
  rgbLedWrite(KB_RGB_PIN, sc(r), sc(g), sc(b));
}

// LED:
//   red (steady)             stopped / overflow: clear it from the app
//   fast purple flash        typing
//   blue flash               only a controller is connected (phone/laptop over BLE or on the setup Wi-Fi)
//   green flash              only the target PC is connected (USB)
//   blue, blue, green, green controller and PC both connected
//   faint white pulse        nothing connected
static void updateLed(uint32_t now) {
  const bool controller = bleConnected || wifiPortalClientCount() > 0;
  const bool pc = usbOn;
  const bool on = (now % 500) < 300;                 // 300 ms on, 200 ms off per flash

  if (aborted || overflow)          led(40, 0, 0);
  else if (pc && (flags() & FL_TYPING)) led((now % 120) < 60 ? 35 : 0, 0, (now % 120) < 60 ? 35 : 0);
  else if (controller && pc) {
    const bool blue = ((now / 500) % 4) < 2;         // B B G G
    if (!on)       led(0, 0, 0);
    else if (blue) led(0, 0, 40);
    else           led(0, 35, 0);
  }
  else if (controller)              led(0, 0, on ? 40 : 0);
  else if (pc)                      led(0, on ? 35 : 0, 0);
  else {
    const uint8_t w = (now % 2000) < 120 ? 8 : 0;    // heartbeat
    led(w, w, w);
  }
}

// ---------------- typing engine ----------------
static void doAbort() {
  xQueueReset(q);
  releaseAll();
  tstate = T_IDLE;
  abortReq = false;
  Serial.println("[q] aborted, queue cleared");
  pingReq = true;
}

static void typingStep(uint32_t now) {
  switch (tstate) {
    case T_IDLE: {
      if (!usbOn) return;                         // keep the queue until the PC is there
      Ev e;
      if (xQueueReceive(q, &e, 0) != pdTRUE) return;
      if (e.type == EV_KEY) {
        sendKeys(e.mod, e.key);
        curMod = e.mod;
        tstate = T_PRESSED;
        tUntil = now + holdMs;
      } else {
        releaseAll();
        tstate = T_DELAY;
        tUntil = now + e.ms;
      }
      break;
    }
    case T_PRESSED: {
      if ((int32_t)(now - tUntil) < 0) return;
      // keep the modifier down if the next key uses the same one (Alt+numpad codes)
      Ev next;
      if (curMod && xQueuePeek(q, &next, 0) == pdTRUE && next.type == EV_KEY && next.mod == curMod) {
        sendKeys(curMod, 0);
      } else {
        releaseAll();
      }
      typed = typed + 1;
      tstate = T_GAP;
      tUntil = now + gapMs;
      break;
    }
    case T_GAP:
      if ((int32_t)(now - tUntil) >= 0) tstate = T_IDLE;
      break;
    case T_DELAY:
      if ((int32_t)(now - tUntil) >= 0) { typed = typed + 1; tstate = T_IDLE; }
      break;
  }
}

static void checkBootButton() {
  static uint32_t downSince = 0;
  if (digitalRead(KB_BOOT_PIN) == LOW) {
    if (!downSince) downSince = millis();
    if (millis() - downSince > 300 && (flags() & FL_TYPING) && !aborted) {
      Serial.println("[btn] BOOT held -> abort");
      aborted = true;
      abortReq = true;
    }
  } else {
    downSince = 0;
  }
}

static KbDeviceStatus deviceStatus() {
  uint8_t f = flags();
  return { bleConnected, (f & FL_USB) != 0, (f & FL_TYPING) != 0 };
}

// ---------------- setup / loop ----------------
void setup() {
  Serial.begin(115200);
  delay(200);
  Serial.println("\nKB Bridge " KB_FW_VERSION);
  pinMode(KB_BOOT_PIN, INPUT_PULLUP);
  settingsLoad();
  holdMs = kbSettings.holdMs;
  gapMs = kbSettings.gapMs;

  q = xQueueCreate(KB_QUEUE_LEN, sizeof(Ev));

  USB.onEvent(usbEvent);
  USB.productName("KB Bridge Keyboard");
  USB.manufacturerName("KB Bridge");
  Keyboard.begin();
  USB.begin();

  setupBle();
  wifiPortalBegin(deviceStatus);
}

void loop() {
  uint32_t now = millis();
  static uint8_t lastFlags = 0xFF;
  static uint32_t lastStatus = 0;

  if (kbTypingDefaultsChanged) {
    kbTypingDefaultsChanged = false;
    holdMs = kbSettings.holdMs;
    gapMs = kbSettings.gapMs;
    Serial.printf("[cfg] defaults hold=%u gap=%u\n", holdMs, gapMs);
  }
  checkBootButton();
  if (abortReq) doAbort();
  typingStep(now);

  uint8_t f = flags();
  bool periodic = (f & FL_TYPING) && now - lastStatus > 150;
  if (pingReq || f != lastFlags || periodic) {
    pingReq = false;
    lastFlags = f;
    lastStatus = now;
    sendStatus();
  }
  updateLed(now);
  wifiPortalLoop();
  delay(1);
}
