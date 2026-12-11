#pragma once
// Wi-Fi setup portal: the ESP always runs its own access point (KB_AP_SSID_PREFIX + MAC suffix,
// password KB_AP_PASSWORD). http://192.168.4.1 shows status, scans for networks and stores the
// network the ESP should join as a station. Credentials live in NVS and survive reboots.

struct KbDeviceStatus {
  bool ble;      // phone connected over BLE
  bool usb;      // PC sees the keyboard
  bool typing;   // keys queued or being typed
};
typedef KbDeviceStatus (*KbStatusFn)();

void wifiPortalBegin(KbStatusFn statusFn);
void wifiPortalLoop();
int wifiPortalClientCount();   // devices joined to the setup network
