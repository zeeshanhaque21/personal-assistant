// Note Buddy phone link (BLE + Wi-Fi HTTP), protocol v1.
// Spec: docs/PHONE_LINK_PROTOCOL.md.
//
// Layout:
//   * bearer token + bond bookkeeping in NVS (namespace "notebuddy")
//   * BLE GATT server (NimBLE-Arduino 2.x) started lazily, only while needed
//   * Wi-Fi STA + WebServer on :80 for bulk note transfer, 90 s idle shutdown
//
// Advertising stops when no awake window remains. Ordinary deep sleep resets
// the stack without a repeated deinit/reinit cycle. All live link state stays
// in this translation unit; the sleep module owns the RTC retry snapshot.

#include "phone_link.h"
#include "../../config.h"
#include "../../globals.h"
#include "../../types.h"
#include "notes.h"
#include "battery.h"
#include "rtc.h"
#include "ui.h"
#include "config_store.h"
#include "record.h"
#include "device_mode.h"
#include "context_store.h"
#include "freertos/queue.h"
#include <atomic>
#include "sleep.h"
#include "sync_policy.h"

#include <WiFi.h>
#include <WebServer.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <ArduinoJson.h>
#include <SD_MMC.h>
#include <esp_mac.h>
#include <Update.h>
#include <esp_ota_ops.h>
#include <mbedtls/sha256.h>

#include "NimBLEDevice.h"

// ─── Protocol constants ─────────────────────────────────────────────────────
#define PL_SERVICE_UUID   "7b3e0001-8c4a-4e0f-9d7a-2f1c5a6b9e10"
#define PL_INFO_UUID      "7b3e0002-8c4a-4e0f-9d7a-2f1c5a6b9e10"
#define PL_STATUS_UUID    "7b3e0003-8c4a-4e0f-9d7a-2f1c5a6b9e10"
#define PL_COMMAND_UUID   "7b3e0004-8c4a-4e0f-9d7a-2f1c5a6b9e10"
#define PL_RESPONSE_UUID  "7b3e0005-8c4a-4e0f-9d7a-2f1c5a6b9e10"

#define PL_PROTOCOL_VER   1
#define PL_MFG_COMPANY    0xFFFF
#define PL_ADV_INTERVAL   160          // 100 ms  (0.625 ms units)
#define PL_PAIRING_MS     (3UL * 60UL * 1000UL)   // pairing mode lasts 3 minutes
#define PL_RECORD_ADV_MS  syncpolicy::DISCOVERY_MS
#define PL_WAKE_ADV_MS    ULTRA_SLEEP_MS           // advertise from wake until idle sleep
#define PL_WIFI_IDLE_MS   (90UL * 1000UL)         // HTTP idle shutdown
#define PL_WIFI_CONNECT_MS 20000UL                // "wifi" op connect timeout

// ─── NVS ────────────────────────────────────────────────────────────────────
static Preferences plPrefs;
static const char* PL_NS       = "notebuddy";
static const char* PL_KEY_TOKEN = "pltoken";    // 64 hex chars
static const char* PL_KEY_BOND  = "plbonded";   // 0/1 cached bond flag

// Test builds define PHONE_LINK_INSECURE_TEST=1 to drop the BLE encryption
// requirement for automated Mac testing.  Release builds never set it.
#ifdef PHONE_LINK_INSECURE_TEST
  #define PL_INSECURE 1
  #warning "PHONE_LINK_INSECURE_TEST=1: BLE encryption requirement disabled"
#else
  #define PL_INSECURE 0
#endif

// ─── State ──────────────────────────────────────────────────────────────────
static bool      s_bleUp        = false;   // NimBLE stack initialised
static bool      s_advertising  = false;
static bool      s_pairing      = false;
static uint32_t  s_pairingUntil = 0;
static uint32_t  s_advUntil     = 0;       // record-triggered advertising deadline
static std::atomic<uint32_t> s_passkey{0};
static std::atomic<bool> s_connected{false};
static bool      s_bonded       = false;
static String    s_token;
static String    s_name;
static String    s_macStr;
static char      s_macSuffix[5] = "0000";

static bool      s_wifiUp       = false;
static bool      s_httpUp       = false;
static uint32_t  s_lastReqMs    = 0;
static bool      s_wifiConnecting = false;
static bool      s_ntpPending     = false;   // SNTP started, waiting for the first reply
static uint32_t  s_wifiConnectStart = 0;
// Which network the current/last attempt was on: 0 = home, 1 = the phone's
// hotspot.  Declared with the rest of the state because statusJson() reports it.
static uint8_t   s_wifiNet = 0;
static String s_apSsid, s_apPass;
static bool s_transferSession = false;
static bool s_otaActive = false;
static uint32_t s_finishAtMs = 0;
static uint32_t s_nextSyncAtMs = 0;
static std::atomic<uint32_t> s_linkEpoch{0};
static std::atomic<bool> s_statusDirty{false};
static std::atomic<uint16_t> s_connectionHandle{0xffff};
static std::atomic<bool> s_authenticated{false};
struct QueuedCommand { uint32_t epoch; char body[512]; };
static QueueHandle_t s_commands = nullptr;
static String    s_ip;
static WebServer s_http(80);
static bool      s_mdnsStarted  = false;
static uint16_t  s_pendingWifiId = 0;   // Command id awaiting a wifi_up result

static NimBLEServer*          s_server    = nullptr;
static NimBLECharacteristic*  s_statusChr = nullptr;
static NimBLECharacteristic*  s_respChr   = nullptr;

// Fired when a bond is added/removed so the cached flag and Status stay fresh.
static bool s_needBondRefresh = false;

// OTA rollback: the running image marks itself valid only after the boot
// self-test passes.  verifyRollbackLater() (defined in the .ino) returns true
// so Arduino does not auto-validate a freshly OTA'd image.
static bool     s_selfTestPassed = false;
static uint32_t s_bootMs         = 0;   // millis() at first loop tick
static bool s_syncActive = false;
static bool s_sleepRequested = false;
static uint32_t s_syncStartMs = 0;
static int s_syncPending = 0;

// ─── Forward decls ──────────────────────────────────────────────────────────
static void   bleStart();
static void   bleStop();
static void   updateAdvertising();
static void   buildAdvPayload(NimBLEAdvertisementData& adv, NimBLEAdvertisementData& scan);
static void   notifyStatus();
static void   publishStatus();
static String statusJson();
static String infoJson();
static void   httpSetupRoutes();
static void   wifiUp();
static void   wifiDown();
static bool   httpAuthorized();
static int    pendingCount();
static bool   findNoteByUid(const String& uid, int& outNum);
static void   handleCommand(const String& body);

// ════════════════════════════════════════════════════════════════════════════
//  Small helpers
// ════════════════════════════════════════════════════════════════════════════

static String randomHex(size_t bytes) {
  static const char* hex = "0123456789abcdef";
  String out;
  out.reserve(bytes * 2);
  for (size_t i = 0; i < bytes; i++) {
    uint8_t b = (uint8_t)esp_random();
    out += hex[(b >> 4) & 0x0F];
    out += hex[b & 0x0F];
  }
  return out;
}


static int pendingCount() {
  int n = 0;
  for (int i = 0; i < (int)noteIndex.size(); i++)
    if (!noteTransferred(noteIndex[i].num)) n++;
  return n;
}

// Resolve a protocol uid ("<created_unix>-<num>") to a note number.
static bool findNoteByUid(const String& uid, int& outNum) {
  int dash = uid.lastIndexOf('-');
  if (dash <= 0) return false;
  int num = uid.substring(dash + 1).toInt();
  for (int i = 0; i < (int)noteIndex.size(); i++) {
    if (noteIndex[i].num == num) {
      uint32_t created = noteCreatedUnix(num);
      String want = uid.substring(0, dash);
      if (String(created) == want) { outNum = num; return true; }
    }
  }
  return false;
}

static String noteUidFor(int num) {
  return String(noteCreatedUnix(num)) + "-" + String(num);
}

// ════════════════════════════════════════════════════════════════════════════
//  JSON builders
// ════════════════════════════════════════════════════════════════════════════

static const char* wifiStateStr() {
  if (s_wifiUp)         return "up";
  if (s_wifiConnecting) return "connecting";
  if (cfg::hasWifi())   return "down";
  return "unconfigured";
}

static String statusJson() {
  JsonDocument doc;
  doc["bat"]     = readBatteryPercent();
  doc["chg"]     = isBatteryCharging();
  doc["rec"]     = (state == STATE_RECORDING || alwaysOnRunning());
  doc["mode"]    = cfg::alwaysOnMode() ? "always_on" : "standby";
  doc["capture"] = alwaysOnRunning();
  doc["drops"] = g_aoStats.droppedFrames;
  doc["device_ap"] = true;
  doc["pending"] = pendingCount();
  doc["wifi"]    = wifiStateStr();
  doc["ip"]      = s_wifiUp ? s_ip : "";
  doc["port"]    = 80;
  doc["ssid"]    = s_wifiNet == 2 ? s_apSsid : (s_wifiNet == 1 ? cfg::wifiFallbackSsid() : cfg::wifiSsid());
  // Which network the device is actually on, so the app can say "reachable on
  // the hotspot" rather than leaving the user wondering why the LAN address
  // does not answer.
  doc["net"]     = s_wifiUp ? (s_wifiNet == 2 ? "device_ap" : (s_wifiNet == 1 ? "fallback" : "home")) : "";
  String out;
  serializeJson(doc, out);
  return out;
}

static String infoJson() {
  JsonDocument doc;
  doc["v"]    = PL_PROTOCOL_VER;
  doc["name"] = s_name;
  doc["fw"]   = FIRMWARE_VERSION;
  doc["mac"]  = s_macStr;
  doc["bat"]         = readBatteryPercent();
  doc["chg"]         = isBatteryCharging();
  doc["sd_used_mb"]  = (uint32_t)(SD_MMC.usedBytes() / (1024ULL * 1024ULL));
  doc["sd_total_mb"] = (uint32_t)(SD_MMC.totalBytes() / (1024ULL * 1024ULL));
  doc["notes"]       = (int)noteIndex.size();
  doc["pending"]     = pendingCount();

  // OTA slot state: which app partition the running image is on, and whether
  // a freshly OTA'd image is still pending the boot self-test.
  const esp_partition_t* running = esp_ota_get_running_partition();
  esp_ota_img_states_t st = ESP_OTA_IMG_UNDEFINED;
  bool pendingVerify = false;
  const char* slot = "app0";
  if (running) {
    slot = (running->subtype == ESP_PARTITION_SUBTYPE_APP_OTA_1) ? "app1" : "app0";
    if (esp_ota_get_state_partition(running, &st) == ESP_OK) {
      pendingVerify = (st == ESP_OTA_IMG_PENDING_VERIFY);
    }
  }
  JsonObject ota = doc["ota"].to<JsonObject>();
  ota["slot"]           = slot;
  ota["pending_verify"] = pendingVerify;

  String out;
  serializeJson(doc, out);
  return out;
}

// ════════════════════════════════════════════════════════════════════════════
//  BLE
// ════════════════════════════════════════════════════════════════════════════

// ── Passkey: display-only, fixed for the pairing window ─────────────────────
static uint32_t makePasskey() {
  // 6 digits, never all-zero and never 123456 (NimBLE's sentinel default).
  uint32_t k = esp_random() % 1000000;
  if (k == 0 || k == 123456) k = 654321;
  return k;
}

class PlServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer*, NimBLEConnInfo& info) override {
    s_connected = true;
    s_connectionHandle = info.getConnHandle();
    ++s_linkEpoch;
    Serial.println("[phone] BLE connected");
    s_statusDirty = true;
  }

  void onDisconnect(NimBLEServer*, NimBLEConnInfo&, int) override {
    s_connected = false;
    s_connectionHandle = 0xffff;
    s_authenticated = false;
    ++s_linkEpoch;
    Serial.println("[phone] BLE disconnected");
    s_statusDirty = true;
  }

  // DisplayOnly: we generate the passkey the phone must enter.
  uint32_t onPassKeyDisplay() override {
    if (s_passkey == 0) s_passkey = makePasskey();
    return s_passkey;
  }

  void onAuthenticationComplete(NimBLEConnInfo& connInfo) override {
    if (!connInfo.isEncrypted() || !connInfo.isAuthenticated()) return;
    s_authenticated = true;
    s_statusDirty = true;
  }
};

class PlCharCallbacks : public NimBLECharacteristicCallbacks {
  void onSubscribe(NimBLECharacteristic*, NimBLEConnInfo&, uint16_t subValue) override {
    if (subValue > 0) s_statusDirty = true;
  }

  void onWrite(NimBLECharacteristic* chr, NimBLEConnInfo& connInfo) override {
#ifndef PHONE_LINK_INSECURE_TEST
    if (!connInfo.isEncrypted() || !connInfo.isAuthenticated()) return;
#endif
    std::string v = chr->getValue();
    if (!s_commands || v.empty() || v.size() >= sizeof(QueuedCommand::body)) return;
    QueuedCommand command{};
    command.epoch = s_linkEpoch.load();
    memcpy(command.body, v.data(), v.size());
    xQueueSend(s_commands, &command, 0);
  }

  void onRead(NimBLECharacteristic*, NimBLEConnInfo&) override {}
};

static PlServerCallbacks s_serverCb;
static PlCharCallbacks   s_charCb;

// ── Advertising payload per spec ────────────────────────────────────────────
static uint8_t advFlags() {
  uint8_t f = 0;
  if (pendingCount() > 0)         f |= 0x01;   // notes pending
  if (state == STATE_RECORDING || alwaysOnRunning()) f |= 0x02;
  if (s_wifiUp)                   f |= 0x04;   // wifi up
  if (s_pairing)                  f |= 0x08;   // pairing mode
  return f;
}

static void buildAdvPayload(NimBLEAdvertisementData& adv, NimBLEAdvertisementData& scan) {
  uint8_t mfg[6];
  mfg[0] = (uint8_t)(PL_MFG_COMPANY & 0xFF);
  mfg[1] = (uint8_t)((PL_MFG_COMPANY >> 8) & 0xFF);
  mfg[2] = PL_PROTOCOL_VER;
  mfg[3] = advFlags();
  int p = pendingCount(); if (p > 255) p = 255;
  mfg[4] = (uint8_t)p;
  int b = readBatteryPercent(); if (b < 0) b = 0; if (b > 100) b = 100;
  mfg[5] = (uint8_t)b;

  adv.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  adv.addServiceUUID(PL_SERVICE_UUID);
  adv.setManufacturerData(mfg, sizeof(mfg));

  scan.setName(s_name.c_str());
}

static void bleStart() {
  if (s_bleUp) return;

  NimBLEDevice::init(s_name.c_str());
  NimBLEDevice::setPower(3);            // +3 dBm is plenty for a phone in hand

  // LE Secure Connections, bonding, MITM via passkey entry; device displays.
  // In the insecure test build we keep the same GATT shape but drop the
  // encryption requirement so a plain Mac client can exercise the protocol.
  if (!PL_INSECURE) {
    NimBLEDevice::setSecurityAuth(true /*bonding*/, true /*mitm*/, true /*sc*/);
    NimBLEDevice::setSecurityIOCap(BLE_HS_IO_DISPLAY_ONLY);
    NimBLEDevice::setSecurityInitKey(BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID);
    NimBLEDevice::setSecurityRespKey(BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID);
    NimBLEDevice::setSecurityPasskey(s_passkey ? s_passkey.load() : makePasskey());
  }

  s_server = NimBLEDevice::createServer();
  s_server->setCallbacks(&s_serverCb, false);

  NimBLEService* svc = s_server->createService(PL_SERVICE_UUID);

  NimBLECharacteristic* info = svc->createCharacteristic(
      PL_INFO_UUID, NIMBLE_PROPERTY::READ);
  info->setValue(infoJson().c_str());

  // Status/Command/Response require an encrypted link (except in test builds).
  uint32_t statusProps = NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY;
  uint32_t cmdProps    = NIMBLE_PROPERTY::WRITE;
  uint32_t respProps   = NIMBLE_PROPERTY::NOTIFY;
  if (!PL_INSECURE) {
    // Status reads and Command writes require an encrypted link.  NimBLE has no
    // NOTIFY_ENC flag: the encrypted Command write gates responses anyway.
    statusProps |= NIMBLE_PROPERTY::READ_ENC;
    cmdProps    |= NIMBLE_PROPERTY::WRITE_ENC;
  }
  s_statusChr = svc->createCharacteristic(PL_STATUS_UUID, statusProps);
  s_statusChr->setValue(statusJson().c_str());

  NimBLECharacteristic* cmd = svc->createCharacteristic(PL_COMMAND_UUID, cmdProps);
  cmd->setCallbacks(&s_charCb);

  s_respChr = svc->createCharacteristic(PL_RESPONSE_UUID, respProps);

  s_server->start();

  s_bleUp = true;
  Serial.printf("[phone] BLE up, name=%s passkey=%06u\n",
                s_name.c_str(), (unsigned)s_passkey);
}

static void bleStop() {
  if (!s_bleUp) return;
  s_advertising = false;
  s_connected   = false;
  s_server      = nullptr;
  s_statusChr   = nullptr;
  s_respChr     = nullptr;
  NimBLEDevice::deinit(true);   // true = clear stored attributes
  s_bleUp = false;
  Serial.println("[phone] BLE down");
}

static void updateAdvertising() {
  bool needAdv = s_pairing || s_connected ||
                 (s_advUntil && (int32_t)(s_advUntil - millis()) > 0) || isBatteryCharging();
  if (needAdv) bleStart();
  if (!s_bleUp) return;

  if (!needAdv) {
    if (s_advertising) {
      NimBLEDevice::getAdvertising()->stop();
      s_advertising = false;
      Serial.println("[phone] advertising stopped");
    }
    return;
  }
  if (s_connected) {
    if (s_advertising) { NimBLEDevice::getAdvertising()->stop(); s_advertising = false; }
    return;
  }

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  NimBLEAdvertisementData advData, scanData;
  buildAdvPayload(advData, scanData);
  adv->setAdvertisementData(advData);
  adv->setScanResponseData(scanData);
  adv->enableScanResponse(true);
  adv->setMinInterval(PL_ADV_INTERVAL);
  adv->setMaxInterval(PL_ADV_INTERVAL);
  if (!s_advertising) {
    adv->start();
    s_advertising = true;
    Serial.printf("[phone] advertising (flags=0x%02x pending=%d)\n",
                  advFlags(), pendingCount());
  } else {
    // Already advertising: refresh the payload in place.
    adv->start();   // NimBLE re-reads advData on start
  }
}

static void notifyStatus() {
  if (!s_statusChr) return;
  s_statusChr->setValue(statusJson().c_str());
  if (s_connected) s_statusChr->notify();
}

// Called whenever a status field may have changed.
static void publishStatus() {
  if (!s_bleUp) return;
  notifyStatus();
  // Adv payload carries pending/wifi/pairing flags: refresh when advertising.
  if (s_advertising) updateAdvertising();
}

// ════════════════════════════════════════════════════════════════════════════
//  Command handler
// ════════════════════════════════════════════════════════════════════════════

static void sendResponse(int id, bool ok, const char* err,
                         const char* k1 = nullptr, const char* v1 = nullptr,
                         const char* k2 = nullptr, const char* v2 = nullptr,
                         const char* k3 = nullptr, const char* v3 = nullptr) {
  JsonDocument doc;
  doc["id"] = id;
  doc["ok"] = ok;
  if (!ok && err) {
    doc["err"] = err;
  } else {
    if (k1 && v1) doc[k1] = v1;
    if (k2 && v2) doc[k2] = v2;
    if (k3 && v3) doc[k3] = v3;
  }
  String out;
  serializeJson(doc, out);
  if (s_respChr && s_connected) {
    s_respChr->setValue(out.c_str());
    s_respChr->notify();
  }
  if ((k2 && !strcmp(k2, "pass")) || (k1 && !strcmp(k1, "token"))) Serial.printf("[phone] private response id=%d\n", id);
  else Serial.printf("[phone] resp %s\n", out.c_str());
}

static void handleCommand(const String& body) {
  JsonDocument doc;
  DeserializationError e = deserializeJson(doc, body);
  int id = doc["id"] | 0;
  if (e) { sendResponse(id, false, "bad_json"); return; }

  const char* op = doc["op"] | "";

  if (!strcmp(op, "get_token")) {
    sendResponse(id, true, nullptr, "token", s_token.c_str());

  } else if (!strcmp(op, "set_mode")) {
    DeviceMode mode;
    if (!parseDeviceMode(doc["mode"] | "", mode)) { sendResponse(id, false, "bad_mode"); return; }
    if (s_otaActive || !setDeviceMode(mode)) { sendResponse(id, false, "mode_failed"); return; }
    publishStatus();
    sendResponse(id, true, nullptr, "mode", deviceModeName(mode));

  } else if (!strcmp(op, "ap_start")) {
    if (state == STATE_RECORDING || transferServerActive || s_otaActive) {
      sendResponse(id, false, "busy"); return;
    }
    if (doc["retry"] | false) syncResetRetries(pendingCount());
    if (s_wifiNet != 2 || !s_wifiUp) {
      wifiDown();
      s_apSsid = String("NoteBuddy-") + s_macSuffix;
      s_apPass = randomHex(8);
      WiFi.persistent(false);
      WiFi.mode(WIFI_AP);
      if (!WiFi.softAP(s_apSsid.c_str(), s_apPass.c_str(), 1, false, 1)) {
        wifiDown(); sendResponse(id, false, "ap_failed"); return;
      }
      s_wifiNet = 2;
      s_wifiUp = true;
      s_ip = WiFi.softAPIP().toString();
      httpSetupRoutes();
      s_http.begin();
      s_httpUp = true;
    }
    s_lastReqMs = millis();
    s_nextSyncAtMs = 0;
    s_transferSession = true;
    s_sleepRequested = false;
    s_finishAtMs = 0;
    publishStatus();
    sendResponse(id, true, nullptr, "ssid", s_apSsid.c_str(), "pass", s_apPass.c_str(), "ip", s_ip.c_str());

  } else if (!strcmp(op, "sync_done")) {
    sendResponse(id, true, nullptr);
    s_finishAtMs = millis() + 250;

  } else if (!strcmp(op, "wifi")) {
    if (state == STATE_RECORDING || transferServerActive || s_otaActive) {
      sendResponse(id, false, "busy"); return;
    }
    const char* ssid = doc["ssid"] | "";
    const char* pass = doc["pass"] | "";
    if (!strlen(ssid)) { sendResponse(id, false, "wifi_failed"); return; }
    cfg::setWifi(ssid, pass);
    // Deferred: connect completes in loop().  Blocking here would stall the
    // NimBLE host task and the controller drops the link mid-command.
    wifiUp();
    if (s_wifiUp) sendResponse(id, true, nullptr, "ip", s_ip.c_str());
    else          s_pendingWifiId = (uint16_t)id;

  } else if (!strcmp(op, "wifi_down")) {
    if (state == STATE_RECORDING || transferServerActive || s_otaActive) {
      sendResponse(id, false, "busy"); return;
    }
    s_pendingWifiId = 0;
    // Use the same bounded completion path as sync_done so stale discovery state cannot count success as failure.
    s_finishAtMs = millis() + 250;
    s_transferSession = false;
    wifiDown();
    sendResponse(id, true, nullptr);

  } else if (!strcmp(op, "wifi_up")) {
    if (state == STATE_RECORDING || transferServerActive || s_otaActive) {
      sendResponse(id, false, "busy"); return;
    }
    if (!cfg::hasWifi() && !cfg::hasWifiFallback()) {
      sendResponse(id, false, "wifi_failed"); return;
    }
    if (s_wifiNet == 2 && s_wifiUp) wifiDown();
    s_nextSyncAtMs = 0;
    s_transferSession = true;
    s_sleepRequested = false;
    s_finishAtMs = 0;
    wifiUp();
    if (s_wifiUp) sendResponse(id, true, nullptr, "ip", s_ip.c_str());
    else          s_pendingWifiId = (uint16_t)id;

  } else if (!strcmp(op, "wifi_fallback")) {
    // The phone provisions its own hotspot here, so notes still transfer when
    // the two are on different networks.  An empty ssid clears it.
    const char* fbSsid = doc["ssid"] | "";
    const char* fbPass = doc["pass"] | "";
    if (!strlen(fbSsid)) {
      cfg::clearWifiFallback();
      sendResponse(id, true, nullptr, "fallback_cleared", "1");
      return;
    }
    if (!cfg::setWifiFallback(fbSsid, fbPass)) { sendResponse(id, false, "wifi_failed"); return; }
    // Only bring it up if the home network is not already working: a fallback
    // that hijacks a working primary would move the device off-LAN for nothing.
    if (!s_wifiUp) { wifiUp(); }
    sendResponse(id, true, nullptr, "fallback_set", "1");
  } else if (!strcmp(op, "rotate_token")) {
    phonelink::rotateToken();
    sendResponse(id, true, nullptr, "token", s_token.c_str());

  } else if (!strcmp(op, "set_time")) {
    time_t unix = (time_t)(doc["unix"] | 0);
    const char* tz = doc["tz"] | "";
    if (unix > 1700000000 && unix < 4102444800) {
      timeval tv; tv.tv_sec = unix; tv.tv_usec = 0;
      settimeofday(&tv, nullptr);
      if (strlen(tz)) { setenv("TZ", tz, 1); tzset(); }
      rtcSyncChipFromSystem();
      timeReady = true;
    }
    sendResponse(id, true, nullptr, nullptr, nullptr);

  } else if (!strcmp(op, "context")) {
    // Authenticated, bounded recording-context update.  Applied on the
    // application owner (this runs from the drained command queue), never in a
    // NimBLE callback.  Only the latest permitted fix is stored; an update that
    // fails validation leaves the previous snapshot untouched.
    bool ok = ctxstore::applyUpdate(body);
    sendResponse(id, ok, ok ? nullptr : "bad_context");

  } else if (!strcmp(op, "unpair")) {
    phonelink::unpair();
    sendResponse(id, true, nullptr, nullptr, nullptr);

  } else {
    sendResponse(id, false, "unknown_op");
  }
}

static void dispatchQueuedCommand(bool streaming = false) {
  QueuedCommand command;
  if (!s_commands || xQueueReceive(s_commands, &command, 0) != pdTRUE ||
      !s_connected || command.epoch != s_linkEpoch.load()) return;
  if (streaming) {
    JsonDocument doc;
    if (!deserializeJson(doc, command.body) && strcmp(doc["op"] | "", "set_mode")) {
      sendResponse(doc["id"] | 0, false, "busy");
      return;
    }
  }
  handleCommand(String(command.body));
}

// ════════════════════════════════════════════════════════════════════════════
//  Wi-Fi + HTTP
// ════════════════════════════════════════════════════════════════════════════

static bool httpAuthorized() {
  if (!s_http.hasHeader("Authorization")) return false;
  String h = s_http.header("Authorization");
  return h == ("Bearer " + s_token);
}

static void sendErr(int code, const char* err) {
  JsonDocument doc;
  doc["err"] = err;
  String out;
  serializeJson(doc, out);
  s_http.send(code, "application/json", out);
}

static void touchWifiActivity() {
  if (httpAuthorized()) s_lastReqMs = millis();
}

// Bring up one of the two configured networks.  The home network is preferred;
// the fallback is the phone's hotspot, provisioned over BLE.
static void wifiBeginNetwork(uint8_t which) {
  s_wifiNet = which;
  s_wifiConnecting = true;
  s_wifiConnectStart = millis();
  if (which == 1) WiFi.begin(cfg::wifiFallbackSsid().c_str(), cfg::wifiFallbackPass().c_str());
  else            WiFi.begin(cfg::wifiSsid().c_str(), cfg::wifiPass().c_str());
}

static void wifiUp() {
  if (s_wifiUp) { s_lastReqMs = millis(); return; }
  if (!cfg::hasWifi() && !cfg::hasWifiFallback()) { s_httpUp = false; }
  WiFi.persistent(false);
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(false);
  if (cfg::hasWifi()) {
    wifiBeginNetwork(0);
  } else if (cfg::hasWifiFallback()) {
    wifiBeginNetwork(1);
  }
  if (!s_httpUp) {
    httpSetupRoutes();
    s_http.begin();
    s_httpUp = true;
  }
  s_lastReqMs = millis();
}

static void wifiDown() {
  if (s_httpUp) { s_http.stop(); s_httpUp = false; }
  if (s_mdnsStarted) { MDNS.end(); s_mdnsStarted = false; }
  if (s_wifiNet == 2) WiFi.softAPdisconnect(true);
  else WiFi.disconnect(true);
  WiFi.mode(WIFI_OFF);
  s_wifiUp = false;
  s_wifiConnecting = false;
  s_transferSession = false;
  s_ip = "";
  s_apPass = "";
  Serial.println("[phone] wifi down (idle)");
  publishStatus();
}

// ── HTTP handlers ───────────────────────────────────────────────────────────

static void handleInfo() {
  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  s_http.send(200, "application/json", infoJson());
}

static void handleNotes() {
  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  bool pendingOnly = s_http.hasArg("pending") && s_http.arg("pending") == "1";

  JsonDocument doc;
  // The response is a JSON array; build it with ArduinoJson but splice in the
  // context object we serialize ourselves, so the exact bytes round-trip with
  // what the phone sends and what the host test exercises.
  String out;
  out.reserve(128 + noteIndex.size() * 160);
  out = "[";
  bool first = true;
  for (int i = 0; i < (int)noteIndex.size(); i++) {
    int num = noteIndex[i].num;
    bool tr = noteTransferred(num);
    if (pendingOnly && tr) continue;

    size_t bytes = noteWavBytes(num);
    uint32_t dataBytes = (bytes > 44) ? (uint32_t)(bytes - 44) : 0;

    JsonDocument o;
    o["uid"]         = noteUidFor(num);
    o["num"]         = num;
    o["created"]     = noteCreatedUnix(num);
    o["duration_ms"] = (uint32_t)((uint64_t)dataBytes * 1000UL / (SAMPLE_RATE * 2));
    o["bytes"]       = (uint32_t)bytes;
    JsonArray tg = o["tags"].to<JsonArray>();
    if (strlen(noteIndex[i].tag)) tg.add(noteIndex[i].tag);
    o["transferred"] = tr;

    String entry;
    serializeJson(o, entry);
    // serializeJson yields "{...}"; inject the context member before the brace.
    char ctxObj[640];
    ctxObj[0] = 0;
    recctx::Context ctx;
    String meta = readNoteMetaRaw(num);
    if (meta.length() && recctx::parseMeta(meta.c_str(), meta.length(), ctx)) {
      recctx::serializeWireObject(ctx, ctxObj, sizeof(ctxObj));
    }
    if (ctxObj[0] && entry.length() >= 2) {
      entry.remove(entry.length() - 1);   // drop closing '}'
      entry += ",\"context\":";
      entry += ctxObj;
      entry += "}";
    }
    if (!first) out += ",";
    out += entry;
    first = false;
  }
  out += "]";
  s_http.send(200, "application/json", out);
}

// A path like /api/v1/notes/<uid>/audio or /api/v1/notes/<uid> is dispatched
// here because core 3.2.0's WebServer has no brace-wildcard URI support.
// Extracts the uid segment; returns false if the path shape is wrong.
static bool parseUidPath(const String& uri, String& uid, String& tail) {
  const String prefix = "/api/v1/notes/";
  if (!uri.startsWith(prefix)) return false;
  String rest = uri.substring(prefix.length());
  int slash = rest.indexOf('/');
  if (slash < 0) { uid = rest; tail = ""; }
  else           { uid = rest.substring(0, slash); tail = rest.substring(slash + 1); }
  return uid.length() > 0;
}

static void handleAudio(const String& uid) {
  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  if (state == STATE_RECORDING) { sendErr(503, "recording"); return; }

  int num = -1;
  if (!findNoteByUid(uid, num)) { sendErr(404, "not_found"); return; }

  String path = noteWavPath(num);
  File f = SD_MMC.open(path.c_str());
  if (!f) { sendErr(404, "not_found"); return; }
  size_t total = f.size();

  // Optional resume: a single "Range: bytes=N-".
  size_t start = 0;
  bool didRange = false;
  if (s_http.hasHeader("Range")) {
    String r = s_http.header("Range");
    int eq = r.indexOf("bytes=");
    if (eq >= 0) {
      int dash = r.indexOf('-', eq);
      long n = r.substring(eq + 6, dash >= 0 ? dash : r.length()).toInt();
      if (n > 0 && (size_t)n < total) { start = (size_t)n; didRange = true; }
    }
  }

  if (start >= total) { f.close(); sendErr(416, "range"); return; }

  if (didRange) {
    char cr[64];
    snprintf(cr, sizeof(cr), "bytes %u-%u/%u",
             (unsigned)start, (unsigned)(total - 1), (unsigned)total);
    s_http.sendHeader("Accept-Ranges", "bytes");
    s_http.sendHeader("Content-Range", cr);
    s_http.setContentLength(total - start);
    s_http.send(206, "audio/wav", "");
  } else {
    s_http.sendHeader("Accept-Ranges", "bytes");
    s_http.setContentLength(total);
    s_http.send(200, "audio/wav", "");
  }

  NetworkClient client = s_http.client();
  client.setTimeout(1);
  f.seek(start);
  uint8_t buf[1024];
  while (f.available() && client.connected()) {
    const uint32_t drainStarted = millis();
    while (alwaysOnPoll() && millis() - drainStarted < 8) {}
    dispatchQueuedCommand(true);
    serviceTransferControls();
    size_t n = f.read(buf, sizeof(buf));
    if (!n) break;
    if (client.write(buf, n) != n) break;
    touchWifiActivity();
  }
  f.close();
  // A 12 h note streams for many minutes, far past PL_WIFI_IDLE_MS, so the idle
  // check in loop() would shut Wi-Fi down the instant the body ends - before the
  // client has drained the socket tail or sent its ack. Restart the idle clock.
  touchWifiActivity();
}

// POST /api/v1/context : the same validated recording-context update over the
// supported Wi-Fi session path, so a BLE handshake is not the only way to keep
// the device current.  Body is a bounded JSON object, exactly the BLE payload.
static void handleContext() {
  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  String body = s_http.hasArg("plain") ? s_http.arg("plain") : String();
  if (body.length() == 0 || body.length() > 480) { sendErr(400, "bad_context"); return; }
  if (!ctxstore::applyUpdate(body)) { sendErr(400, "bad_context"); return; }
  JsonDocument doc;
  doc["ok"] = true;
  String out; serializeJson(doc, out);
  s_http.send(200, "application/json", out);
}

static void handleAck(const String& uid) {  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  int num = -1;
  if (!findNoteByUid(uid, num)) { sendErr(404, "not_found"); return; }

  String title;
  if (s_http.hasArg("plain")) {
    JsonDocument doc;
    if (!deserializeJson(doc, s_http.arg("plain"))) {
      const char* t = doc["title"] | "";
      title = t;
    }
  }
  markNoteTransferred(num, title.length() ? title.c_str() : nullptr);
  // A failed SD metadata write is not a successful sync and must not reset
  // the retry ceiling or tell the phone that its ACK was durably accepted.
  if (!noteTransferred(num)) { sendErr(500, "ack_not_saved"); return; }
  s_syncPending = pendingCount();
  syncResetRetries(s_syncPending);
  publishStatus();
  s_http.send(204, "text/plain", "");
}

static void handleDelete(const String& uid) {
  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  int num = -1;
  if (!findNoteByUid(uid, num)) { sendErr(404, "not_found"); return; }
  if (!noteTransferred(num)) { sendErr(409, "not_transferred"); return; }
  deleteNote(num);          // removes wav/txt/meta and updates the index
  publishStatus();
  s_http.send(204, "text/plain", "");
}

// Dispatcher for /api/v1/notes/<uid>[/audio].
static void handleNoteUri() {
  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  String uid, tail;
  if (!parseUidPath(s_http.uri(), uid, tail)) { sendErr(404, "not_found"); return; }
  if (tail == "audio")      handleAudio(uid);
  else if (tail == "")      handleDelete(uid);
  else                      sendErr(404, "not_found");
}

static void handleAckUri() {
  touchWifiActivity();
  if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
  String uid, tail;
  if (!parseUidPath(s_http.uri(), uid, tail) || tail != "ack") {
    sendErr(404, "not_found"); return;
  }
  handleAck(uid);
}

// ── OTA upload ──────────────────────────────────────────────────────────────
// POST /api/v1/ota : raw app image, exact Content-Length, X-Firmware-SHA256.
// Streamed into the inactive slot while hashed; the running slot is untouched
// on any failure.  A successful upload reboots into the new (pending-verify)
// slot after 1500 ms.
//
// Core 3.2.0's WebServer consumes the whole POST body into one RAM buffer
// before the route handler runs, so reading s_http.client() in the handler
// finds nothing.  Use the raw-stream API: the 4th on() argument receives the
// body in HTTP_RAW_BUFLEN chunks, which is exactly what streaming-to-Update
// needs.  All validation happens on RAW_START; a refusal aborts the stream and
// the route handler turns the recorded status into the spec response.

static String   s_otaWantHex;           // expected SHA-256, lowercase hex
static size_t   s_otaTotal = 0;         // declared Content-Length
static size_t   s_otaGot = 0;           // bytes streamed so far
static int      s_otaErr = 0;           // 0 = ok; else HTTP status to return
static const char* s_otaErrName = "bad_image";
static mbedtls_sha256_context s_otaSha;

static void otaReset() {
  s_otaActive = false;
  s_otaGot = 0;
  s_otaTotal = 0;
  s_otaErr = 0;
  s_otaErrName = "bad_image";
  s_otaWantHex = "";
}

// Raw-stream callback: START validates and opens the update; WRITE hashes and
// writes; END verifies SHA and finalises; ABORTED rolls back the inactive slot.
static void handleOtaRaw() {
  HTTPRaw &raw = s_http.raw();

  if (raw.status == RAW_START) {
    touchWifiActivity();
    s_otaActive = false;
    s_otaErr = 0;
    s_otaGot = 0;

    if (!httpAuthorized())          { s_otaErr = 401; s_otaErrName = "unauthorized"; return; }
    if (state == STATE_RECORDING || alwaysOnRunning()) { s_otaErr = 503; s_otaErrName = "recording"; return; }
    if (!isBatteryCharging() && readBatteryPercent() < 30) {
      s_otaErr = 409; s_otaErrName = "low_battery"; return;
    }

    size_t total = (size_t)s_http.clientContentLength();
    const esp_partition_t* target = esp_ota_get_next_update_partition(nullptr);
    if (!target || total == 0)      { s_otaErr = 400; s_otaErrName = "bad_image";  return; }
    if (total > target->size)       { s_otaErr = 413; s_otaErrName = "too_large";  return; }

    String wantHex = s_http.hasHeader("X-Firmware-SHA256")
                       ? s_http.header("X-Firmware-SHA256") : "";
    wantHex.trim(); wantHex.toLowerCase();
    if (wantHex.length() != 64)     { s_otaErr = 400; s_otaErrName = "sha_mismatch"; return; }

    if (!Update.begin(total, U_FLASH)) {
      Serial.printf("[ota] begin failed err=%u\n", (unsigned)Update.getError());
      s_otaErr = 400; s_otaErrName = "bad_image";
      return;
    }
    // No Update.setMD5() here: passing nullptr dereferences it in strlen() and
    // panics (Updater.cpp:488).  Leaving MD5 unset makes Update skip its own MD5
    // check, which is what we want - the body is verified with SHA-256 below.

    mbedtls_sha256_init(&s_otaSha);
    mbedtls_sha256_starts(&s_otaSha, 0);   // 0 = SHA-256 (not SHA-224)
    s_otaTotal   = total;
    s_otaWantHex = wantHex;
    s_otaActive  = true;
    return;
  }

  // A refused START leaves the stream to be drained; drop the bytes.
  if (!s_otaActive) {
    if (raw.status == RAW_END || raw.status == RAW_ABORTED) s_otaActive = false;
    return;
  }

  if (raw.status == RAW_WRITE) {
    mbedtls_sha256_update(&s_otaSha, raw.buf, raw.currentSize);
    if (Update.write(raw.buf, raw.currentSize) != raw.currentSize) {
      s_otaErr = 400; s_otaErrName = "bad_image";
      Update.abort();
      s_otaActive = false;
      Serial.printf("[ota] write failed err=%u\n", (unsigned)Update.getError());
      return;
    }
    s_otaGot += raw.currentSize;
    return;
  }

  // RAW_END / RAW_ABORTED: finalise the hash so the context is always freed.
  uint8_t digest[32];
  mbedtls_sha256_finish(&s_otaSha, digest);
  mbedtls_sha256_free(&s_otaSha);
  s_otaActive = false;

  if (raw.status == RAW_ABORTED) {
    s_otaErr = 400; s_otaErrName = "bad_image";
    Update.abort();
    Serial.printf("[ota] aborted got=%u want=%u\n", (unsigned)s_otaGot, (unsigned)s_otaTotal);
    return;
  }

  if (s_otaGot != s_otaTotal) {
    s_otaErr = 400; s_otaErrName = "bad_image";
    Update.abort();
    Serial.printf("[ota] short read got=%u want=%u\n", (unsigned)s_otaGot, (unsigned)s_otaTotal);
    return;
  }

  char gotHex[65];
  static const char* hex = "0123456789abcdef";
  for (int i = 0; i < 32; i++) {
    gotHex[i * 2]     = hex[(digest[i] >> 4) & 0xF];
    gotHex[i * 2 + 1] = hex[digest[i] & 0xF];
  }
  gotHex[64] = 0;
  if (s_otaWantHex != gotHex) {
    s_otaErr = 400; s_otaErrName = "sha_mismatch";
    Update.abort();
    Serial.println("[ota] sha_mismatch");
    return;
  }

  // SHA matches; magic/chip checks already ran inside Update.
  if (!Update.end(true)) {
    s_otaErr = 400; s_otaErrName = "bad_image";
    Update.abort();
    Serial.printf("[ota] end failed err=%u\n", (unsigned)Update.getError());
    return;
  }
  if (!Update.isFinished()) { s_otaErr = 400; s_otaErrName = "bad_image"; return; }
  Serial.printf("[ota] image ok (%u bytes), rebooting\n", (unsigned)s_otaGot);
}

// Route handler: runs after the raw body is streamed, so it only writes the
// response for the outcome the raw callback recorded.
static void handleOta() {
  touchWifiActivity();
  if (s_otaErr) {
    int st = s_otaErr;
    const char* err = s_otaErrName;
    otaReset();
    sendErr(st, err);
    return;
  }
  if (!s_otaActive && s_otaTotal == 0) { sendErr(400, "bad_image"); return; }

  JsonDocument doc;
  doc["ok"] = true;
  doc["fw"] = FIRMWARE_VERSION;
  doc["reboot_in_ms"] = 1500;
  String out; serializeJson(doc, out);
  otaReset();
  s_http.send(200, "application/json", out);

  delay(100);
  ESP.restart();
}

static void httpSetupRoutes() {
  // Core 3.2.0 WebServer collects only Authorization and ETag by default, so
  // Range must be registered explicitly or hasHeader("Range") is always false.
  // X-Firmware-SHA256 is the same story for the OTA endpoint.
  static const char* kHeaders[] = {"Range", "X-Firmware-SHA256"};
  s_http.collectHeaders(kHeaders, 2);

  s_http.on("/api/v1/info",  HTTP_GET, handleInfo);
  s_http.on("/api/v1/notes", HTTP_GET, handleNotes);
  s_http.on("/api/v1/context", HTTP_POST, handleContext);
  // The 4th argument is the raw-stream callback: core 3.2.0 buffers a POST body
  // in RAM before the route handler, so the image must be streamed here.
  s_http.on("/api/v1/ota",   HTTP_POST, handleOta, handleOtaRaw);
  // Core 3.2.0's Uri::canHandle is exact string equality (no brace or regex
  // matcher), so /api/v1/notes/<uid>[/audio][/ack] can never match a
  // registered URI.  Route every such path from the not-found hook instead.
  s_http.onNotFound([]() {
    touchWifiActivity();
    String uri = s_http.uri();

    if (uri.startsWith("/api/v1/notes/")) {
      if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
      if (s_http.method() == HTTP_POST)   { handleAckUri();    return; }
      if (s_http.method() == HTTP_DELETE) { handleNoteUri();   return; }
      if (s_http.method() == HTTP_GET) {
        // GET /notes/<uid>/audio only; a bare uid GET is not a route.
        String uid, tail;
        if (parseUidPath(uri, uid, tail) && tail == "audio") {
          handleAudio(uid);
        } else {
          sendErr(404, "not_found");
        }
        return;
      }
      sendErr(404, "not_found");
      return;
    }

    if (!httpAuthorized()) { sendErr(401, "unauthorized"); return; }
    sendErr(404, "not_found");
  });
}

// ════════════════════════════════════════════════════════════════════════════
//  Public API
// ════════════════════════════════════════════════════════════════════════════

namespace phonelink {

void suspend() {
  s_pairing = false;
  s_advUntil = 0;
  s_syncActive = false;
  s_sleepRequested = false;
  wifiDown();
  bleStop();
}

void begin() {
  s_commands = xQueueCreate(4, sizeof(QueuedCommand));
  if (!s_commands) { Serial.println("[phone] command queue allocation failed"); return; }
  plPrefs.begin(PL_NS, false);

  s_token = plPrefs.getString(PL_KEY_TOKEN, "");
  if (s_token.length() != 64) {
    s_token = randomHex(32);
    plPrefs.putString(PL_KEY_TOKEN, s_token);
    Serial.println("[phone] generated HTTP token");
  }

  s_bonded = plPrefs.getBool(PL_KEY_BOND, false);
  // NimBLE bond info is authoritative, but only after the stack is up.  If the
  // cached flag says bonded we trust it here; otherwise we verify on BLE start.

  // Wi-Fi STA MAC from eFuse, stable and independent of Wi-Fi init state.
  // WiFi.macAddress() before WiFi.mode() returns the base eFuse MAC, which is
  // the BT MAC, not the Wi-Fi MAC the phone keys on (spec requires the Wi-Fi MAC).
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  char macStr[18];
  snprintf(macStr, sizeof(macStr), "%02x:%02x:%02x:%02x:%02x:%02x",
           mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
  s_macStr = macStr;
  snprintf(s_macSuffix, sizeof(s_macSuffix), "%02X%02X", mac[4], mac[5]);
  s_name = String("NoteBuddy-") + s_macSuffix;

  Serial.printf("[phone] name=%s mac=%s bonded=%d\n",
                s_name.c_str(), s_macStr.c_str(), (int)s_bonded);
  syncReconcilePending(pendingCount());

  // First boot with no bond: pair automatically (spec: "automatically on first
  // boot when no bond exists"), for the standard 3-minute window.
  if (!s_bonded) enterPairingMode();
  // Any wake (button press, reset) makes the device reachable until it sleeps
  // again, so a paired phone's "Sync now" works after the user taps a button.
  else s_advUntil = millis() + PL_WAKE_ADV_MS;
  updateAdvertising();
  if (s_bonded && pendingCount() > 0 && !syncOfferOnWake()) {
    s_syncActive = true;
    s_syncPending = pendingCount();
    s_syncStartMs = millis();
    s_advUntil = s_syncStartMs + PL_RECORD_ADV_MS;
  }

  // No valid RTC time (never set, or the battery ran flat): bring Wi-Fi up once
  // so loop() can fetch NTP. It idles down after 90 s like any wifi_up.
  if (!timeReady && cfg::hasWifi()) {
    Serial.println("[time] fetching NTP");
    wifiUp();
  }
}

void loop() {
  uint32_t now = millis();
  if (s_authenticated.exchange(false) && s_connected) {
    s_bonded = true;
    s_pairing = false;
    plPrefs.putBool(PL_KEY_BOND, true);
  }
  if (s_statusDirty.exchange(false)) { updateAdvertising(); publishStatus(); }
  dispatchQueuedCommand();
  static bool lastCaptureRunning = false;
  if (lastCaptureRunning != alwaysOnRunning()) {
    lastCaptureRunning = alwaysOnRunning();
    publishStatus();
  }
  static uint32_t lastDrops = 0, lastDropStatusMs = 0;
  if (g_aoStats.droppedFrames != lastDrops && now - lastDropStatusMs >= 1000) {
    lastDrops = g_aoStats.droppedFrames;
    lastDropStatusMs = now;
    publishStatus();
  }

  now = millis();
  if ((s_finishAtMs && (int32_t)(now - s_finishAtMs) >= 0) ||
      (s_transferSession && syncpolicy::sessionExpired(now, s_lastReqMs))) {
    s_finishAtMs = 0;
    s_transferSession = false;
    s_syncActive = false;
    s_syncPending = pendingCount();
    if (s_syncPending) syncAttemptFailed(s_syncPending);
    uint32_t retry = s_syncPending ? syncRetrySeconds() : 0;
    s_nextSyncAtMs = cfg::alwaysOnMode() && retry ? now + retry * 1000UL : 0;
    wifiDown();
    s_advUntil = 0;
    s_sleepRequested = !cfg::alwaysOnMode();
    if (s_server && s_connectionHandle != 0xffff) s_server->disconnect(s_connectionHandle);
    updateAdvertising();
  }

  // Pairing window expiry.
  if (cfg::alwaysOnMode() && s_nextSyncAtMs && !s_syncActive && !s_transferSession &&
      (int32_t)(now - s_nextSyncAtMs) >= 0) {
    s_nextSyncAtMs = 0;
    s_syncPending = pendingCount();
    s_syncActive = s_bonded && s_syncPending > 0;
    s_sleepRequested = false;
    s_syncStartMs = now;
    s_advUntil = now + syncpolicy::DISCOVERY_MS;
    updateAdvertising();
    publishStatus();
  }
  if (s_pairing && (int32_t)(now - s_pairingUntil) >= 0) {
    s_pairing = false;
    Serial.println("[phone] pairing window closed");
    publishStatus();
  }

  // Record-triggered advertising expiry.
  if (s_advUntil && (int32_t)(now - s_advUntil) >= 0) {
    s_advUntil = 0;
    updateAdvertising();
  }

  // Wi-Fi connect completion.
  if (s_wifiConnecting && WiFi.status() == WL_CONNECTED) {
    s_wifiConnecting = false;
    s_wifiUp = true;
    s_ip = WiFi.localIP().toString();
    s_lastReqMs = now;
    if (s_httpUp) {
      if (s_mdnsStarted) { MDNS.end(); }
      MDNS.begin(s_name.c_str());
      MDNS.addService("notebuddy", "tcp", 80);  // protocol id, kept across the rename
      s_mdnsStarted = true;
    }
    Serial.printf("[phone] wifi up ip=%s\n", s_ip.c_str());
    if (!timeReady) {
      // Non-blocking: lwIP SNTP runs in the background; completion is checked below.
      configTime(0, 0, "pool.ntp.org", "time.google.com", "time.cloudflare.com");
      s_ntpPending = true;
    }
    publishStatus();
    if (s_pendingWifiId) {
      sendResponse(s_pendingWifiId, true, nullptr, "ip", s_ip.c_str());
      s_pendingWifiId = 0;
    }
  }

  if (s_ntpPending && time(nullptr) > 1700000000) {
    s_ntpPending = false;
    if (!timeReady) {
      setenv("TZ", DEVICE_TZ_POSIX, 1);
      tzset();
      rtcSyncChipFromSystem();
      timeReady = true;
      Serial.printf("[time] NTP ok, RTC set to %s\n", rtcUtcIso().c_str());
    }
  }

  // Connect timeout. The home network is tried first; if it does not come up
  // and a fallback (the phone's hotspot) is provisioned, try that before
  // reporting failure.  Independent of s_pendingWifiId so it also applies to a
  // wifi_up the app triggered on its own.
  if (s_wifiConnecting && s_wifiConnectStart &&
      now - s_wifiConnectStart >= PL_WIFI_CONNECT_MS) {
    if (s_wifiNet == 0 && cfg::hasWifiFallback()) {
      Serial.println("[phone] wifi primary unreachable, trying fallback");
      WiFi.disconnect(true);
      delay(50);
      wifiBeginNetwork(1);
      publishStatus();
    } else {
      s_wifiConnecting = false;
      if (s_pendingWifiId) {
        sendResponse(s_pendingWifiId, false, "wifi_failed");
        s_pendingWifiId = 0;
      }
      publishStatus();
    }
  }

  // Serve HTTP while up.
  if (s_httpUp) s_http.handleClient();

  // Wi-Fi idle shutdown (but never while recording).  Re-read millis(): a
  // handler just served may have updated s_lastReqMs past `now`, and the
  // unsigned subtraction would underflow into a spurious immediate shutdown.
  now = millis();
  if (s_wifiUp && !s_transferSession && state != STATE_RECORDING && now - s_lastReqMs >= PL_WIFI_IDLE_MS) {
    wifiDown();
  }

  // Discovery is short; a connected phone gets a bounded transfer window.
  // HTTP handlers run to completion before this check, so no file is cut off
  // halfway through a request. OTA has its own timeout and restart handling.
  if (s_syncActive && !s_transferSession && state != STATE_RECORDING && !s_otaActive) {
    const uint32_t elapsed = now - ((s_wifiUp || s_wifiConnecting) ? s_lastReqMs : s_syncStartMs);
    if (syncpolicy::windowEnded(elapsed, s_syncPending, s_connected,
                                s_wifiConnecting || s_wifiUp)) {
      if (s_syncPending) syncAttemptFailed(pendingCount());
      uint32_t retry = s_syncPending ? syncRetrySeconds() : 0;
      s_nextSyncAtMs = cfg::alwaysOnMode() && retry ? now + retry * 1000UL : 0;
      s_syncActive = false;
      s_sleepRequested = true;
      s_advUntil = 0;
      wifiDown();
      if (s_server && s_connectionHandle != 0xffff) s_server->disconnect(s_connectionHandle);
      updateAdvertising();
      Serial.printf("[phone] sync window ended, failures=%u\n", syncFailureCount());
    }
  }

  // Re-evaluate advertising lazily (cheap: only touches NimBLE when it flips).
  static uint32_t lastAdvCheck = 0;
  if (now - lastAdvCheck > 3000) {
    lastAdvCheck = now;
    bool usb = isBatteryCharging();
    if (usb && !s_advertising) updateAdvertising();
    else if (!usb && !s_pairing && !s_connected && s_advUntil == 0 && s_advertising) {
      updateAdvertising();   // handles stop()
    }
  }
}

uint32_t enterPairingMode() {
  s_passkey = makePasskey();
  s_pairing = true;
  s_pairingUntil = millis() + PL_PAIRING_MS;
  NimBLEDevice::setSecurityPasskey(s_passkey);
  bleStart();
  updateAdvertising();
  Serial.printf("[phone] pairing mode passkey=%06u\n", (unsigned)s_passkey);
  publishStatus();
  return s_passkey;
}

void exitPairingMode() {
  if (!s_pairing) return;
  s_pairing = false;
  updateAdvertising();
}

bool isPairing()      { return s_pairing; }
bool isAdvertising()  { return s_advertising; }

LinkState getState() {
  LinkState ls;
  ls.bonded    = s_bonded;
  ls.connected = s_connected;
  ls.wifiUp    = s_wifiUp;
  ls.ip        = s_ip;
  ls.name      = s_name;
  ls.pending   = pendingCount();
  ls.passkey   = s_pairing ? s_passkey.load() : 0;
  return ls;
}

String statusLine() {
  if (s_pairing) {
    // Zero-pad like the passkey line; "Pair 12345" for 012345 invites typing the wrong code.
    char pk[8]; snprintf(pk, sizeof(pk), "%06u", (unsigned)s_passkey);
    return String("Pair ") + pk;
  }
  if (s_connected) return s_wifiUp ? ("Linked " + s_ip) : "Linked";
  if (s_bonded)    return "Paired";
  return "Not paired";
}

void notifyNoteSaved() {
  // A new recording starts a fresh bounded retry budget.
  requestSync();
}

void requestSync() {
  s_nextSyncAtMs = 0;
  s_syncPending = pendingCount();
  syncResetRetries(s_syncPending);
  s_sleepRequested = false;
  s_syncActive = s_bonded && s_syncPending > 0;
  s_syncStartMs = millis();
  s_advUntil = millis() + PL_RECORD_ADV_MS;
  updateAdvertising();
  publishStatus();
}

bool syncReadyForSleep() { return s_sleepRequested; }

bool holdAwake() {
  return s_pairing || s_otaActive ||
         (!s_sleepRequested && (s_syncActive || s_wifiConnecting || s_wifiUp));
}

bool recordingActive() { return state == STATE_RECORDING || alwaysOnRunning(); }

void unpair() {
  NimBLEDevice::deleteAllBonds();
  s_bonded = false;
  s_pairing = false;
  plPrefs.putBool(PL_KEY_BOND, false);
  plPrefs.remove(PL_KEY_TOKEN);
  s_token = randomHex(32);
  plPrefs.putString(PL_KEY_TOKEN, s_token);
  Serial.println("[phone] unpaired, bond + token cleared");
  publishStatus();
}

String rotateToken() {
  s_token = randomHex(32);
  plPrefs.putString(PL_KEY_TOKEN, s_token);
  Serial.println("[phone] token rotated");
  return s_token;
}

String token() { return s_token; }

// ── OTA rollback self-test ──────────────────────────────────────────────────
// The image boots in pending-verify state.  Mark it valid only once display,
// SD and BLE are all up and the main loop has run for 30 s.  A crash or reset
// before this leaves the pending flag set, so the bootloader reverts.
bool selfTestPassed() { return s_selfTestPassed; }

void loopSelfTest() {
  if (s_selfTestPassed) return;
  if (s_bootMs == 0) s_bootMs = millis();

  bool displayOk = (display != nullptr);
  bool sdOk      = SD_MMC.totalBytes() > 0;
  bool bleOk     = s_bleUp;   // BLE started (pairing/advertising or connected)
  bool alive30s  = (millis() - s_bootMs) >= 30000UL;

  if (displayOk && sdOk && bleOk && alive30s) {
    esp_err_t e = esp_ota_mark_app_valid_cancel_rollback();
    s_selfTestPassed = true;
    Serial.printf("[ota] self-test passed, app marked valid (err=%d)\n", (int)e);
  }
}

}  // namespace phonelink
