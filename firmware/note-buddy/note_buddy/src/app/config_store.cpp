#include "config_store.h"
#include "../../config.h"
#include <Preferences.h>
#include <string.h>
#include "../../secrets.h"

namespace {
  Preferences prefs;
  bool modeAlwaysOn = false;
  const char* NS = "notebuddy";

  // secrets.h ships with "...." placeholders; treat all-dots or empty as unset.
  bool isPlaceholder(const char* s) {
    if (!s || s[0] == '\0') return true;
    return strspn(s, ".") == strlen(s);
  }

  // Validated Groq model IDs for AI enrichment.
  // Keep in sync with the portal dropdown in network.cpp.
  const char* const GROQ_ENRICH_MODELS[] = {
    "llama-3.3-70b-versatile",
    "llama-3.1-8b-instant",
    "llama-4-scout-17b-16e-instruct"
  };
  const int GROQ_ENRICH_MODEL_COUNT = 3;
  const char* GROQ_ENRICH_DEFAULT   = "llama-3.3-70b-versatile";
}

namespace cfg {

void begin() {
  prefs.begin(NS, false);
  modeAlwaysOn = prefs.getBool("aomode", false);

  // One-time migration: seed NVS from compiled secrets.h only for real
  // (non-placeholder) values that aren't already stored.
  if (!prefs.isKey("ssid") && !isPlaceholder(WIFI_SSID)) {
    prefs.putString("ssid", WIFI_SSID);
    prefs.putString("pass", WIFI_PASS);
  }
  if (!prefs.isKey("oaikey") && !isPlaceholder(OPENAI_KEY)) {
    prefs.putString("oaikey", OPENAI_KEY);
  }
#ifdef GITHUB_TOKEN
  if (!prefs.isKey("ghtok") && !isPlaceholder(GITHUB_TOKEN)) {
    prefs.putString("ghtok", GITHUB_TOKEN);
  }
#endif

  // cfgv=1: force AI-enrich back on if it was ever inadvertently cleared.
  if (!prefs.isKey("cfgv")) {
    prefs.putBool("ghai", true);
    prefs.putUInt("cfgv", 1);
  }

  // cfgv=2: auto-default enrichment provider.
  // If a Groq key already exists and no enrichment provider has been chosen
  // yet, pre-select Groq so existing Groq users get the free path immediately.
  if (!prefs.isKey("enrichprov")) {
    uint8_t def = (groqKey().length() > 0) ? 1 : 0;
    prefs.putUChar("enrichprov", def);
  }
  if (!prefs.isKey("enrichmdl")) {
    prefs.putString("enrichmdl", GROQ_ENRICH_DEFAULT);
  }
}

String  wifiSsid()  { return prefs.getString("ssid",    ""); }
String  wifiPass()  { return prefs.getString("pass",    ""); }
String  openaiKey() { return prefs.getString("oaikey",  ""); }
String  groqKey()   { return prefs.getString("groqkey", ""); }

uint8_t sttProvider() { return (uint8_t)prefs.getUChar("sttprov", 0); }

bool hasWifi()      { return wifiSsid().length() > 0; }
bool hasOpenAiKey() { return openaiKey().length() > 0; }
bool hasGroqKey()   { return groqKey().length() > 0; }
bool hasSttKey()    { return hasOpenAiKey() || hasGroqKey(); }

bool setWifi(const String& ssid, const String& pass) {
  if (ssid.length() == 0) return false;
  prefs.putString("ssid", ssid);
  prefs.putString("pass", pass);
  return true;
}

// ── Wi-Fi fallback ───────────────────────────────────────────────────────────────────────────────────────────
// A second network, used only when the primary cannot be reached.  The phone
// provisions its own hotspot here so notes still transfer when the two are on
// different networks.  Absent keys = feature off, and nothing else changes.
String wifiFallbackSsid() { return prefs.getString("fbssid", ""); }
String wifiFallbackPass() { return prefs.getString("fbpass", ""); }
bool   hasWifiFallback() { return wifiFallbackSsid().length() > 0; }

bool setWifiFallback(const String& ssid, const String& pass) {
  if (ssid.length() == 0) { clearWifiFallback(); return false; }
  prefs.putString("fbssid", ssid);
  prefs.putString("fbpass", pass);
  return true;
}

void clearWifiFallback() {
  prefs.remove("fbssid");
  prefs.remove("fbpass");
}

bool setOpenAiKey(const String& key) {
  prefs.putString("oaikey", key);
  return true;
}

bool setGroqKey(const String& key) {
  prefs.putString("groqkey", key);
  return true;
}

void setSttProvider(uint8_t p) { prefs.putUChar("sttprov", p); }

// ── AI enrichment ────────────────────────────────────────────────────────────────────────────────────────

uint8_t enrichProvider() {
  return (uint8_t)prefs.getUChar("enrichprov", 0);
}

String enrichModel() {
  String m = prefs.getString("enrichmdl", GROQ_ENRICH_DEFAULT);
  // Validate — reject anything not in the allowlist.
  for (int i = 0; i < GROQ_ENRICH_MODEL_COUNT; i++)
    if (m == GROQ_ENRICH_MODELS[i]) return m;
  return String(GROQ_ENRICH_DEFAULT);
}

void setEnrichProvider(uint8_t p) { prefs.putUChar("enrichprov", p); }

void setEnrichModel(const String& model) {
  // Only store validated model IDs.
  for (int i = 0; i < GROQ_ENRICH_MODEL_COUNT; i++) {
    if (model == GROQ_ENRICH_MODELS[i]) {
      prefs.putString("enrichmdl", model);
      return;
    }
  }
  // Silently ignore unknown values.
}

// ── GitHub / Obsidian vault ──────────────────────────────────────────────────────────────────────────

String githubToken()  { return prefs.getString("ghtok",    ""); }
String githubRepo()   { return prefs.getString("ghrepo",   ""); }
String githubBranch() { String b = prefs.getString("ghbranch", ""); return b.length() ? b : "main"; }
String githubDir()    { String d = prefs.getString("ghdir",    ""); return d.length() ? d : "VoiceNotes"; }
bool   githubEnabled()  { return prefs.getBool("ghon", false); }
bool   githubAiEnrich() { return prefs.getBool("ghai", true);  }

bool hasGithub() {
  return githubEnabled() && githubToken().length() > 0 && githubRepo().indexOf('/') > 0;
}

bool setGithubToken(const String& token) { prefs.putString("ghtok", token); return true; }

bool setGithubRepo(const String& ownerRepo) {
  String r = ownerRepo; r.trim();
  while (r.endsWith("/")) r.remove(r.length() - 1);
  if (r.indexOf('/') <= 0 || r.indexOf('/') != r.lastIndexOf('/')) return false;
  prefs.putString("ghrepo", r);
  return true;
}

bool setGithubBranch(const String& branch) {
  String b = branch; b.trim();
  prefs.putString("ghbranch", b);
  return true;
}

bool setGithubDir(const String& dir) {
  String d = dir; d.trim();
  while (d.endsWith("/"))   d.remove(d.length() - 1);
  while (d.startsWith("/")) d.remove(0, 1);
  prefs.putString("ghdir", d);
  return true;
}

void setGithubEnabled(bool on)  { prefs.putBool("ghon", on); }
void setGithubAiEnrich(bool on) { prefs.putBool("ghai", on); }

// ── Touch behaviour ─────────────────────────────────────────────────────────────────────────────────────────────

bool idleTouchRecord()           { return prefs.getBool("idlerec", false); }
void setIdleTouchRecord(bool on) { prefs.putBool("idlerec", on); }

// ── Stay awake ────────────────────────────────────────────────────────────────────────────────────────────────
// Never deep-sleep, so the USB-Serial/JTAG peripheral stays powered and esptool
// can still reach the chip.  Default false — it drains the pack, so it is a
// debugging aid rather than a mode to leave on.
// factoryReset() calls prefs.clear() which covers this key automatically.
bool stayAwake()           { return prefs.getBool("stayawake", false); }
void setStayAwake(bool on) { prefs.putBool("stayawake", on); }

bool alwaysOnMode() { return modeAlwaysOn; }
bool setAlwaysOnMode(bool on) {
  if (modeAlwaysOn == on) return true;
  if (prefs.putBool("aomode", on) != 1 || prefs.getBool("aomode", !on) != on) return false;
  modeAlwaysOn = on;
  return true;
}

// ── Note numbering ───────────────────────────────────────────────────────────────────────────────────────────
// Reserved and committed before a recording opens its file, so the number is
// spent even if the take is lost.  A gap in the sequence is harmless; handing
// the same number to two recordings is not.  seedIfMissing is used only on the
// first call after an upgrade, so numbering continues past whatever is already
// on the card rather than restarting and overwriting it.
int claimNoteNumber(uint32_t seedIfMissing) {
  const char* KEY = "nextnote";
  if (!prefs.isKey(KEY)) prefs.putUInt(KEY, seedIfMissing);
  uint32_t next = prefs.getUInt(KEY, 1);
  prefs.putUInt(KEY, next + 1);
  return (int)next;
}

// ── Minimum recording threshold ──────────────────────────────────────────────────────────────────────────────────
// Valid values stored: 0 (off), 1, 2, 5 seconds.
// Default 0 = off (keep all recordings).
// factoryReset() calls prefs.clear() which covers this key automatically.

uint8_t minRecSecs() { return (uint8_t)prefs.getUChar("minrec", MIN_REC_SECS_DEFAULT); }
void setMinRecSecs(uint8_t secs) { prefs.putUChar("minrec", secs); }

void factoryReset() { prefs.clear(); modeAlwaysOn = false; }

void resetWifi() {
  prefs.remove("ssid");
  prefs.remove("pass");
  // The fallback is a network too: leaving it behind after a "reset Wi-Fi"
  // would silently rejoin the phone's hotspot on the next boot.
  clearWifiFallback();
}

void resetKeys() {
  prefs.remove("oaikey");
  prefs.remove("groqkey");
  prefs.remove("ghtok");
  prefs.remove("ghrepo");
  prefs.remove("ghbranch");
  prefs.remove("ghdir");
  prefs.remove("ghon");
  prefs.remove("sttprov");
  prefs.remove("enrichprov");
  prefs.remove("enrichmdl");
}

}  // namespace cfg
