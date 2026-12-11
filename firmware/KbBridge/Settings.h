#pragma once
// Device settings kept in flash (NVS namespace "kb"). Defaults come from config.h.
#include <Arduino.h>

struct KbSettings {
  String   name;        // BLE name; the setup network is "<name>-XXXX"
  uint32_t passkey;     // BLE pairing passkey, 0..999999
  String   apPass;      // setup network password, 8..63 chars
  uint8_t  holdMs;      // default key hold time (the app can override per job)
  uint8_t  gapMs;       // default pause between keys
  uint8_t  ledPct;      // LED brightness 0..100
};

extern KbSettings kbSettings;
extern volatile bool kbTypingDefaultsChanged;   // set by the web page, applied by the main loop

void settingsLoad();
void settingsSave();

// Validation shared by the web page. Each returns "" when the value is fine, else a message.
String settingsCheckName(const String& v);
String settingsCheckApPass(const String& v);

// mDNS / DHCP host name derived from the device name: lower case, letters, digits and '-'.
String settingsHostName();
