#include "Settings.h"
#include <Preferences.h>
#include "config.h"

KbSettings kbSettings;
volatile bool kbTypingDefaultsChanged = false;

void settingsLoad() {
  Preferences p;
  p.begin("kb", true);
  kbSettings.name    = p.getString("name", KB_DEVICE_NAME);
  kbSettings.passkey = p.getUInt("passkey", KB_PASSKEY);
  kbSettings.apPass  = p.getString("appass", KB_AP_PASSWORD);
  kbSettings.holdMs  = p.getUChar("hold", KB_HOLD_MS);
  kbSettings.gapMs   = p.getUChar("gap", KB_GAP_MS);
  kbSettings.ledPct  = p.getUChar("led", KB_LED_PCT);
  p.end();

  // never boot with values that would lock the user out
  if (settingsCheckName(kbSettings.name).length())     kbSettings.name = KB_DEVICE_NAME;
  if (settingsCheckApPass(kbSettings.apPass).length()) kbSettings.apPass = KB_AP_PASSWORD;
  if (kbSettings.passkey > 999999)                     kbSettings.passkey = KB_PASSKEY;
  kbSettings.holdMs = constrain(kbSettings.holdMs, 2, 100);
  kbSettings.gapMs  = constrain(kbSettings.gapMs, 0, 200);
  kbSettings.ledPct = min<uint8_t>(kbSettings.ledPct, 100);
}

void settingsSave() {
  Preferences p;
  p.begin("kb", false);
  p.putString("name", kbSettings.name);
  p.putUInt("passkey", kbSettings.passkey);
  p.putString("appass", kbSettings.apPass);
  p.putUChar("hold", kbSettings.holdMs);
  p.putUChar("gap", kbSettings.gapMs);
  p.putUChar("led", kbSettings.ledPct);
  p.end();
}

String settingsCheckName(const String& v) {
  if (v.length() < 1 || v.length() > 20) return "Device name: 1 to 20 characters.";
  for (size_t i = 0; i < v.length(); i++) {
    char c = v[i];
    if (!(isalnum((unsigned char)c) || c == '-' || c == '_' || c == ' '))
      return "Device name: letters, digits, space, - and _ only.";
  }
  return "";
}

String settingsCheckApPass(const String& v) {
  if (v.length() < 8 || v.length() > 63) return "Setup network password: 8 to 63 characters.";
  for (size_t i = 0; i < v.length(); i++)
    if ((uint8_t)v[i] < 0x20 || (uint8_t)v[i] > 0x7e) return "Setup network password: plain ASCII characters only.";
  return "";
}

String settingsHostName() {
  String h;
  for (size_t i = 0; i < kbSettings.name.length(); i++) {
    char c = tolower((unsigned char)kbSettings.name[i]);
    if (isalnum((unsigned char)c)) h += c;
    else if (h.length() && h[h.length() - 1] != '-') h += '-';
  }
  while (h.endsWith("-")) h.remove(h.length() - 1);
  return h.length() ? h : String(KB_MDNS_HOST);
}
