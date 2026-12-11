#include "WifiPortal.h"

#include <Arduino.h>
#include <WiFi.h>
#include <WebServer.h>
#include <DNSServer.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <esp_mac.h>
#include "config.h"
#include "Settings.h"

static WebServer server(80);
static DNSServer dns;
static Preferences prefs;
static KbStatusFn getStatus = nullptr;

static String apSsid;
static String staSsid, staPass;            // saved network ("" = none)

// station connection state machine (WiFi auto-reconnect is off: while the station keeps
// retrying it hops channels and the setup AP becomes unusable)
static const uint32_t STA_TRY_MS   = 15000;  // give one attempt this long
static const uint32_t STA_RETRY_MS = 60000;  // then wait this long before the next one
static bool staConnecting = false;
static bool staWasUp = false;
static bool staConnectNow = false;
static uint32_t staAttemptAt = 0;
static uint32_t staGaveUpAt = 0;
static String staLastError;

static uint32_t restartAt = 0;              // reboot requested from the page

static String scanJson = "[]";
static bool scanRunning = false;
static uint32_t scanPendingAt = 0;           // start a scan at this time (0 = none)
static uint32_t scanDoneAt = 0;              // when the cached list was made (0 = never)

// ---------------- helpers ----------------
static String htmlEscape(const String& s) {
  String o;
  o.reserve(s.length() + 8);
  for (size_t i = 0; i < s.length(); i++) {
    char c = s[i];
    switch (c) {
      case '&': o += "&amp;"; break;
      case '<': o += "&lt;"; break;
      case '>': o += "&gt;"; break;
      case '"': o += "&quot;"; break;
      case '\'': o += "&#39;"; break;
      default: o += c;
    }
  }
  return o;
}

static String jsonEscape(const String& s) {
  String o;
  o.reserve(s.length() + 8);
  for (size_t i = 0; i < s.length(); i++) {
    char c = s[i];
    if (c == '"' || c == '\\') { o += '\\'; o += c; }
    else if ((uint8_t)c < 0x20) { char b[8]; snprintf(b, sizeof(b), "\\u%04x", c); o += b; }
    else o += c;
  }
  return o;
}

// Changes are accepted only from devices on the setup network (which needs its password).
// Anyone on the home network could otherwise change the BLE passkey and pair a phone.
static bool fromSetupNetwork() {
  return server.client().localIP() == WiFi.softAPIP();
}

static bool requireSetupNetwork() {
  if (fromSetupNetwork()) return true;
  server.send(403, "text/plain", "Changes are only accepted from the setup network (192.168.4.1).");
  return false;
}

static const char* wlStatusText(wl_status_t s) {
  switch (s) {
    case WL_CONNECTED:      return "connected";
    case WL_NO_SSID_AVAIL:  return "network not found";
    case WL_CONNECT_FAILED: return "wrong password or refused";
    case WL_CONNECTION_LOST:return "connection lost";
    case WL_DISCONNECTED:   return "disconnected";
    default:                return "idle";
  }
}

static void loadCreds() {
  prefs.begin("wifi", true);
  staSsid = prefs.getString("ssid", "");
  staPass = prefs.getString("pass", "");
  prefs.end();
}

static void saveCreds(const String& ssid, const String& pass) {
  prefs.begin("wifi", false);
  if (ssid.isEmpty()) prefs.clear();
  else { prefs.putString("ssid", ssid); prefs.putString("pass", pass); }
  prefs.end();
  staSsid = ssid;
  staPass = pass;
}

// ---------------- page ----------------
static const char PAGE_HEAD[] PROGMEM = R"HTML(<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>KB Bridge setup</title>
<style>
:root{--bg:#f6f7f7;--card:#fff;--fg:#1b1f1f;--mute:#5d6666;--line:#d9dede;--acc:#0b6e6e;--ok:#2e9e44;--bad:#c62828}
@media (prefers-color-scheme:dark){:root{--bg:#121515;--card:#1c2121;--fg:#e8eded;--mute:#9aa5a5;--line:#2f3838;--acc:#5fc9c9}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.45 system-ui,sans-serif}
main{max-width:560px;margin:0 auto;padding:16px}h1{font-size:22px;margin:4px 0 14px}
h2{font-size:15px;margin:0 0 10px;color:var(--mute);font-weight:600;text-transform:uppercase;letter-spacing:.04em}
section{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:14px;margin-bottom:14px}
table{width:100%;border-collapse:collapse}td{padding:4px 0;vertical-align:top}td:first-child{color:var(--mute);width:42%}
.ok{color:var(--ok)}.bad{color:var(--bad)}
label{display:block;font-size:14px;color:var(--mute);margin:10px 0 4px}
input{width:100%;padding:11px;font-size:16px;border:1px solid var(--line);border-radius:8px;background:var(--bg);color:var(--fg)}
button{padding:11px 16px;font-size:16px;border-radius:8px;border:0;background:var(--acc);color:#fff;cursor:pointer}
button.ghost{background:transparent;color:var(--acc);border:1px solid var(--line)}
.row{display:flex;gap:8px;margin-top:14px;flex-wrap:wrap}
ul{list-style:none;margin:0;padding:0}li{display:flex;justify-content:space-between;gap:8px;padding:10px 4px;border-bottom:1px solid var(--line);cursor:pointer}
li:last-child{border:0}li span:last-child{color:var(--mute);white-space:nowrap}.mute{color:var(--mute);font-size:14px}
</style></head><body><main><h1>KB Bridge setup</h1>
)HTML";

static const char PAGE_TAIL[] PROGMEM = R"HTML(
</main><script>
function esc(s){return s.replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
function bars(r){return r>-55?'▂▄▆█':r>-67?'▂▄▆':r>-78?'▂▄':'▂'}
function show(nets){
  const ul=document.getElementById('nets');
  if(!nets.length){ul.innerHTML='<li class="mute">No networks found</li>';return}
  ul.innerHTML='';
  nets.forEach(n=>{const li=document.createElement('li');
    li.innerHTML='<span>'+esc(n.ssid)+(n.open?'':' 🔒')+'</span><span>'+bars(n.rssi)+' '+n.rssi+' dBm</span>';
    li.onclick=()=>{document.getElementById('ssid').value=n.ssid;const p=document.getElementById('pass');p.value='';p.focus();p.scrollIntoView({block:'center'})};
    ul.appendChild(li)})}
async function get(url){
  const c=new AbortController(),t=setTimeout(()=>c.abort(),4000);
  try{return await (await fetch(url,{cache:'no-store',signal:c.signal})).json()}finally{clearTimeout(t)}}
const wait=ms=>new Promise(r=>setTimeout(r,ms));
let busy=false;
async function scan(refresh){
  if(busy)return;busy=true;
  const ul=document.getElementById('nets'),btn=document.getElementById('scanbtn');
  btn.disabled=true;btn.textContent='Searching…';
  try{
    let j=null;
    try{j=await get(refresh?'/scan?refresh=1':'/scan')}catch(e){}
    if(j&&j.have)show(j.nets);else ul.innerHTML='<li class="mute">Searching…</li>';
    for(let i=0;i<30&&(!j||j.scanning||!j.have);i++){
      await wait(1500);
      try{j=await get('/scan')}catch(e){j=null}
    }
    if(j&&j.have)show(j.nets);else ul.innerHTML='<li class="mute">Could not get the list. Tap Search networks again.</li>';
  }finally{busy=false;btn.disabled=false;btn.textContent='Search networks'}}
scan(false);
</script></body></html>)HTML";

static void sendPage(const String& notice) {
  KbDeviceStatus st = getStatus ? getStatus() : KbDeviceStatus{false, false, false};
  bool up = WiFi.status() == WL_CONNECTED;

  String h;
  h.reserve(5000);
  h += FPSTR(PAGE_HEAD);
  if (notice.length()) h += "<section>" + notice + "</section>";

  h += "<section><h2>Status</h2><table>";
  h += "<tr><td>Firmware</td><td>" KB_FW_VERSION "</td></tr>";
  h += "<tr><td>Phone (BLE)</td><td>" + String(st.ble ? "<span class=ok>connected</span>" : "not connected") + "</td></tr>";
  h += "<tr><td>PC (USB)</td><td>" + String(st.usb ? "<span class=ok>keyboard connected</span>" : "not connected") + "</td></tr>";
  if (st.typing) h += "<tr><td>Typing</td><td>in progress</td></tr>";
  h += "<tr><td>Setup network</td><td>" + htmlEscape(apSsid) + "<br>" + WiFi.softAPIP().toString() + "</td></tr>";
  h += "<tr><td>Wi-Fi network</td><td>";
  if (staSsid.isEmpty()) h += "none saved";
  else {
    h += htmlEscape(staSsid) + "<br>";
    if (up) h += "<span class=ok>connected</span>, " + WiFi.localIP().toString() + " (" + String(WiFi.RSSI()) + " dBm)<br>"
                 "<span class=mute>also at http://" + settingsHostName() + ".local</span>";
    else if (staConnecting) h += "connecting…";
    else h += "<span class=bad>not connected</span>" + (staLastError.length() ? ": " + htmlEscape(staLastError) : String()) +
              "<br><span class=mute>retrying every minute</span>";
  }
  h += "</td></tr></table></section>";

  if (!fromSetupNetwork()) {
    h += "<section class=mute>Read-only here. To change settings, join the <b>" + htmlEscape(apSsid) +
         "</b> network and open http://192.168.4.1</section>";
    h += "</main></body></html>";
    server.sendHeader("Cache-Control", "no-store");
    server.send(200, "text/html; charset=utf-8", h);
    return;
  }

  h += "<section><h2>Connect to Wi-Fi</h2>"
       "<div class=row style=\"margin:0 0 8px\"><button type=button class=ghost id=scanbtn onclick=scan(true)>Search networks</button></div>"
       "<ul id=nets><li class=mute>Searching…</li></ul>"
       "<p class=mute>Tap a network, enter its password, then Save and connect.</p>"
       "<form method=post action=/save>"
       "<label for=ssid>Network name</label><input id=ssid name=ssid maxlength=32 required autocapitalize=off autocorrect=off value=\"" +
       htmlEscape(staSsid) + "\">"
       "<label for=pass>Password</label><input id=pass name=pass type=password maxlength=63 autocomplete=off "
       "placeholder=\"" + String(staSsid.length() ? "leave empty to keep the saved one" : "empty for an open network") + "\">"
       "<div class=row><button type=submit>Save and connect</button>";
  if (staSsid.length())
    h += "<button class=ghost type=submit formaction=/forget formnovalidate "
         "onclick=\"return confirm('Forget this network?')\">Forget network</button>";
  h += "</div></form></section>";

  const KbSettings& s = kbSettings;
  char pk[8];
  snprintf(pk, sizeof(pk), "%06u", (unsigned)s.passkey);
  h += "<section><h2>Device</h2><form method=post action=/settings>"
       "<label for=name>Device name <span class=mute>(Bluetooth name; setup network is name-XXXX)</span></label>"
       "<input id=name name=name maxlength=20 required pattern=\"[A-Za-z0-9 _\\-]{1,20}\" value=\"" + htmlEscape(s.name) + "\">"
       "<label for=passkey>Bluetooth passkey <span class=mute>(6 digits, asked when a phone pairs)</span></label>"
       "<input id=passkey name=passkey inputmode=numeric maxlength=6 required pattern=\"[0-9]{6}\" value=\"" + String(pk) + "\">"
       "<label for=appass>Setup network password <span class=mute>(8 to 63 characters)</span></label>"
       "<input id=appass name=appass type=password minlength=8 maxlength=63 autocomplete=off "
       "placeholder=\"leave empty to keep the current one\">"
       "<label for=hold>Key hold time, ms <span class=mute>(2 to 100)</span></label>"
       "<input id=hold name=hold type=number min=2 max=100 required value=" + String(s.holdMs) + ">"
       "<label for=gap>Pause between keys, ms <span class=mute>(0 to 200; the app's speed slider overrides it)</span></label>"
       "<input id=gap name=gap type=number min=0 max=200 required value=" + String(s.gapMs) + ">"
       "<label for=led>LED brightness: <b id=ledv>" + String(s.ledPct) + "</b> %</label>"
       "<input id=led name=led type=range min=0 max=100 value=" + String(s.ledPct) +
       " oninput=\"document.getElementById('ledv').textContent=this.value\">"
       "<p class=mute>Name, passkey and setup password take effect after a restart. "
       "A phone already paired keeps working; a new phone needs the new passkey.</p>"
       "<div class=row><button type=submit>Save settings</button>"
       "<button class=ghost type=submit formaction=/restart formnovalidate "
       "onclick=\"return confirm('Restart the ESP now?')\">Restart</button></div></form></section>";

  h += FPSTR(PAGE_TAIL);
  server.sendHeader("Cache-Control", "no-store");
  server.send(200, "text/html; charset=utf-8", h);
}

// ---------------- handlers ----------------
static void handleRoot() { sendPage(""); }

// Scanning takes the radio off the setup network's channel for a moment, so it never runs
// while a reply is going out: /scan answers from the cached list at once, and a refresh is
// started from the loop a little later. The page polls until the new list is there.
static bool scanJustFinished() {
  int n = WiFi.scanComplete();
  if (n < 0) return false;
  String j = "[";
  int added = 0;
  for (int i = 0; i < n && added < 30; i++) {
    String ssid = WiFi.SSID(i);
    if (ssid.isEmpty()) continue;
    bool dup = false;                        // results are strongest-first: keep the first per SSID
    for (int k = 0; k < i; k++) if (WiFi.SSID(k) == ssid) { dup = true; break; }
    if (dup) continue;
    if (added++) j += ",";
    j += "{\"ssid\":\"" + jsonEscape(ssid) + "\",\"rssi\":" + String(WiFi.RSSI(i)) +
         ",\"open\":" + String(WiFi.encryptionType(i) == WIFI_AUTH_OPEN ? "true" : "false") + "}";
  }
  j += "]";
  scanJson = j;
  scanDoneAt = millis();
  WiFi.scanDelete();
  scanRunning = false;
  Serial.printf("[wifi] scan done, %d networks\n", added);
  return true;
}

static void scanStart() {
  // short dwell per channel keeps the setup network usable while scanning
  if (WiFi.scanNetworks(true, false, false, 120) == WIFI_SCAN_FAILED) {
    Serial.println("[wifi] scan could not start");
    return;
  }
  scanRunning = true;
}

static void handleScan() {
  if (!requireSetupNetwork()) return;
  if (server.hasArg("refresh") && !scanRunning && !scanPendingAt) scanPendingAt = millis() + 300;
  bool busy = scanRunning || scanPendingAt != 0;
  uint32_t age = scanDoneAt ? (millis() - scanDoneAt) / 1000 : 0;
  server.send(200, "application/json",
      String("{\"scanning\":") + (busy ? "true" : "false") + ",\"have\":" + (scanDoneAt ? "true" : "false") +
      ",\"age\":" + String(age) + ",\"nets\":" + scanJson + "}");
}

static void handleSave() {
  if (!requireSetupNetwork()) return;
  String ssid = server.arg("ssid");
  String pass = server.arg("pass");
  ssid.trim();
  if (ssid.isEmpty() || ssid.length() > 32) { sendPage("<span class=bad>Enter a network name (up to 32 characters).</span>"); return; }
  if (pass.isEmpty() && ssid == staSsid) pass = staPass;          // keep the saved password
  if (pass.length() && (pass.length() < 8 || pass.length() > 63)) {
    sendPage("<span class=bad>A Wi-Fi password has 8 to 63 characters.</span>");
    return;
  }
  saveCreds(ssid, pass);
  Serial.printf("[wifi] saved network \"%s\"\n", ssid.c_str());
  staConnectNow = true;
  staLastError = "";
  server.sendHeader("Refresh", "10; url=/");
  sendPage("Saved. Connecting to <b>" + htmlEscape(ssid) + "</b>… this page refreshes in 10 s. "
           "<span class=mute>If your phone drops off the setup network for a moment, rejoin it.</span>");
}

static void handleForget() {
  if (!requireSetupNetwork()) return;
  saveCreds("", "");
  WiFi.disconnect(false, true);
  staConnecting = false;
  staWasUp = false;
  staLastError = "";
  Serial.println("[wifi] network forgotten");
  sendPage("Network forgotten.");
}

static void handleSettings() {
  if (!requireSetupNetwork()) return;
  String name = server.arg("name");
  name.trim();
  String passkey = server.arg("passkey");
  String appass = server.arg("appass");
  long hold = server.arg("hold").toInt();
  long gap = server.arg("gap").toInt();
  long ledPct = server.arg("led").toInt();

  String err = settingsCheckName(name);
  if (err.isEmpty()) {
    bool digits = passkey.length() == 6;
    for (size_t i = 0; digits && i < passkey.length(); i++) digits = isdigit((unsigned char)passkey[i]);
    if (!digits) err = "Bluetooth passkey: exactly 6 digits.";
  }
  if (err.isEmpty() && appass.length()) err = settingsCheckApPass(appass);
  if (err.isEmpty() && (hold < 2 || hold > 100)) err = "Key hold time: 2 to 100 ms.";
  if (err.isEmpty() && (gap < 0 || gap > 200)) err = "Pause between keys: 0 to 200 ms.";
  if (err.isEmpty() && (ledPct < 0 || ledPct > 100)) err = "LED brightness: 0 to 100 %.";
  if (err.length()) { sendPage("<span class=bad>" + htmlEscape(err) + " Nothing was saved.</span>"); return; }

  KbSettings& s = kbSettings;
  bool needRestart = name != s.name || (uint32_t)passkey.toInt() != s.passkey || (appass.length() && appass != s.apPass);
  s.name = name;
  s.passkey = passkey.toInt();
  if (appass.length()) s.apPass = appass;
  s.holdMs = hold;
  s.gapMs = gap;
  s.ledPct = ledPct;
  settingsSave();
  kbTypingDefaultsChanged = true;
  Serial.printf("[cfg] saved: name=%s hold=%u gap=%u led=%u%%%s\n", s.name.c_str(), s.holdMs, s.gapMs, s.ledPct,
                needRestart ? " (restart needed)" : "");
  sendPage(needRestart
      ? String("Saved. <b>Restart</b> (button below) to use the new name, passkey or setup password.")
      : String("Saved."));
}

static void handleRestart() {
  if (!requireSetupNetwork()) return;
  String newAp = kbSettings.name + apSsid.substring(apSsid.lastIndexOf('-'));
  server.send(200, "text/html; charset=utf-8",
      "<!doctype html><meta name=viewport content=\"width=device-width,initial-scale=1\">"
      "<body style=\"font:16px system-ui;padding:16px\">Restarting… Rejoin <b>" + htmlEscape(newAp) +
      "</b> and open <a href=/>http://192.168.4.1</a> in about 10 seconds.</body>");
  Serial.println("[cfg] restart requested from the web page");
  restartAt = millis() + 800;                 // let the reply go out first
}

// Captive portal: send every unknown URL (phone connectivity checks included) to the setup page.
static void handleNotFound() {
  if (server.hostHeader() != WiFi.softAPIP().toString() && WiFi.status() != WL_CONNECTED) {
    server.sendHeader("Location", "http://" + WiFi.softAPIP().toString() + "/", true);
    server.send(302, "text/plain", "");
    return;
  }
  server.send(404, "text/plain", "Not found");
}

// ---------------- station state machine ----------------
static void staStart() {
  Serial.printf("[wifi] connecting to \"%s\"\n", staSsid.c_str());
  WiFi.disconnect(false, false);
  WiFi.begin(staSsid.c_str(), staPass.length() ? staPass.c_str() : nullptr);
  staConnecting = true;
  staAttemptAt = millis();
}

static void staLoop(uint32_t now) {
  wl_status_t s = WiFi.status();
  bool up = s == WL_CONNECTED;

  if (up && !staWasUp) {
    staWasUp = true;
    staConnecting = false;
    staLastError = "";
    Serial.printf("[wifi] connected to \"%s\", IP %s, AP channel now %d\n",
                  staSsid.c_str(), WiFi.localIP().toString().c_str(), WiFi.channel());
  } else if (!up && staWasUp) {
    staWasUp = false;
    staLastError = "connection lost";
    staGaveUpAt = now - STA_RETRY_MS + 5000;      // retry in ~5 s
    Serial.println("[wifi] connection lost");
  }

  if (staSsid.isEmpty()) return;
  if (staConnectNow) { staConnectNow = false; staStart(); return; }
  if (up) return;

  if (staConnecting) {
    if (now - staAttemptAt > STA_TRY_MS) {
      staLastError = wlStatusText(s);
      Serial.printf("[wifi] could not connect: %s (next try in %lus)\n", staLastError.c_str(), STA_RETRY_MS / 1000);
      WiFi.disconnect(false, false);              // stop the station from hopping channels
      staConnecting = false;
      staGaveUpAt = now;
    }
  } else if (!scanRunning && !scanPendingAt && now - staGaveUpAt > STA_RETRY_MS) {
    staStart();
  }
}

// ---------------- public ----------------
void wifiPortalBegin(KbStatusFn statusFn) {
  getStatus = statusFn;
  loadCreds();

  WiFi.persistent(false);              // we keep credentials ourselves
  WiFi.setAutoReconnect(false);
  WiFi.mode(WIFI_AP_STA);
  const String host = settingsHostName();
  WiFi.setHostname(host.c_str());

  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_WIFI_SOFTAP);     // from eFuse: valid before the AP is up
  char suffix[5];
  snprintf(suffix, sizeof(suffix), "%02X%02X", mac[4], mac[5]);
  apSsid = kbSettings.name + "-" + suffix;

  if (WiFi.softAP(apSsid.c_str(), kbSettings.apPass.c_str(), 1, 0, 4))
    Serial.printf("[wifi] setup network \"%s\" up, open http://%s\n", apSsid.c_str(), WiFi.softAPIP().toString().c_str());
  else
    Serial.println("[wifi] could not start the setup network");

  dns.setErrorReplyCode(DNSReplyCode::NoError);
  dns.start(53, "*", WiFi.softAPIP());

  server.on("/", HTTP_GET, handleRoot);
  server.on("/scan", HTTP_GET, handleScan);
  server.on("/save", HTTP_POST, handleSave);
  server.on("/forget", HTTP_POST, handleForget);
  server.on("/settings", HTTP_POST, handleSettings);
  server.on("/restart", HTTP_POST, handleRestart);
  server.onNotFound(handleNotFound);
  server.begin();

  if (MDNS.begin(host.c_str())) MDNS.addService("http", "tcp", 80);

  scanPendingAt = millis() + 500;            // fill the list before anyone joins
  if (staSsid.length()) staConnectNow = true;
  else Serial.println("[wifi] no network saved yet");
}

int wifiPortalClientCount() { return WiFi.softAPgetStationNum(); }

void wifiPortalLoop() {
  dns.processNextRequest();
  server.handleClient();
  uint32_t now = millis();
  if (scanRunning) scanJustFinished();
  else if (scanPendingAt && (int32_t)(now - scanPendingAt) >= 0 && !staConnecting) { scanPendingAt = 0; scanStart(); }
  staLoop(now);
  if (restartAt && (int32_t)(millis() - restartAt) >= 0) ESP.restart();
}
