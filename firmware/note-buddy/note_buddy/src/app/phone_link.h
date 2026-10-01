#pragma once
#include <Arduino.h>

// Note Buddy phone link (BLE + Wi-Fi HTTP), protocol v1.
// Spec: docs/PHONE_LINK_PROTOCOL.md.
//
// The BLE stack is only brought up when it is needed (pairing mode, shortly
// after a saved recording, or while USB power is present) so deep sleep stays
// cheap.  Wi-Fi + HTTP come up on demand (BLE wifi / wifi_up, or the phone
// link menu) and shut down after 90 s with no request.

namespace phonelink {

// ── Lifecycle ───────────────────────────────────────────────────────────────
// Called once from setup(). Loads/creates the HTTP token and opens a pairing,
// manual-wake or bounded pending-note discovery window as appropriate.
void begin();

// Shut down both radios without erasing bonds or config (power diagnostics).
void suspend();

// Call once per loop() tick.  Services advertisement windows, the pairing-mode
// timeout, the Wi-Fi idle shutdown and the HTTP server poll.
void loop();

// ── Pairing mode ────────────────────────────────────────────────────────────
// Enter pairing mode: brings BLE up, advertises for 3 minutes and shows the
// passkey.  Returns the 6-digit passkey (0 if BLE could not start).
uint32_t enterPairingMode();

// Leave pairing mode and stop advertising (unless another reason to advertise).
void exitPairingMode();

// True while pairing mode is active.
bool isPairing();

// True when the device is advertising for any reason.
bool isAdvertising();

// ── Link state (for the on-device UI) ───────────────────────────────────────
struct LinkState {
  bool     bonded;        // a phone bond exists
  bool     connected;     // a phone is connected right now
  bool     wifiUp;        // Wi-Fi + HTTP are up
  String   ip;            // device LAN IP when wifiUp
  String   name;          // NoteBuddy-XXXX
  int      pending;       // notes not yet transferred
  uint32_t passkey;       // current pairing passkey when pairing
};

LinkState getState();

// Human-readable one-line link state for the Settings screen.
String statusLine();

// ── Recording / note hooks ──────────────────────────────────────────────────
// Call after a recording is saved: advertises for 30 seconds with the pending
// flag set, and notifies Status.
void notifyNoteSaved();

// A short coordination window, with a hard deadline even if a phone stalls.
void requestSync();
bool syncReadyForSleep();

// Pairing, bounded coordination, active Wi-Fi transfer or OTA suppress sleep.
bool holdAwake();

// Returns true (and refuses the transfer) while a recording is in progress.
bool recordingActive();

// ── Token / bonding maintenance ─────────────────────────────────────────────
// Delete the bond and the HTTP token (spec op "unpair").
void unpair();

// Regenerate and persist the HTTP bearer token; returns it.
String rotateToken();

// The current HTTP bearer token (never empty after begin()).
String token();

// ── OTA rollback ────────────────────────────────────────────────────────────
// Records that the boot self-test has passed (display, SD, BLE, 30 s alive).
// Call from the main loop once all three are up and the loop has run 30 s.
// Marks the running slot valid via esp_ota_mark_app_valid_cancel_rollback().
void loopSelfTest();

// True once the running image has been marked valid this boot.
bool selfTestPassed();

}  // namespace phonelink
