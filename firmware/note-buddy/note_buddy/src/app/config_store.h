#pragma once
#include <Arduino.h>

namespace cfg {

void    begin();

// ── WiFi ────────────────────────────────────────────────────────────────────
String  wifiSsid();
String  wifiPass();
bool    hasWifi();
bool    setWifi(const String& ssid, const String& pass);

// ── Wi-Fi fallback (the phone's hotspot) ─────────────────────────────────────
// A second network, tried only when the primary is unreachable.  The phone
// provisions this with its own hotspot credentials so notes still transfer
// when the two are on different networks.  Default empty = feature off.
String  wifiFallbackSsid();
String  wifiFallbackPass();
bool    hasWifiFallback();
bool    setWifiFallback(const String& ssid, const String& pass);
void    clearWifiFallback();

// ── OpenAI ──────────────────────────────────────────────────────────────────
String  openaiKey();
bool    hasOpenAiKey();
bool    setOpenAiKey(const String& key);

// ── Groq ────────────────────────────────────────────────────────────────────
String  groqKey();
bool    hasGroqKey();
bool    setGroqKey(const String& key);

// ── STT provider ────────────────────────────────────────────────────────────
// 0 = OpenAI whisper-1  |  1 = Groq whisper-large-v3-turbo
uint8_t sttProvider();
void    setSttProvider(uint8_t p);
bool    hasSttKey();

// ── AI enrichment provider + model ──────────────────────────────────────────
// enrichProvider(): 0 = OpenAI gpt-4o-mini  |  1 = Groq (model selectable)
// enrichModel():    one of the three validated Groq model IDs below.
//   "llama-3.3-70b-versatile"       – best quality,  30 RPM free
//   "llama-3.1-8b-instant"          – fastest/lightest, 30 RPM free
//   "llama-4-scout-17b-16e-instruct" – newer model,   15 RPM free
// When provider is OpenAI the model is always gpt-4o-mini (not configurable).
uint8_t enrichProvider();
String  enrichModel();
void    setEnrichProvider(uint8_t p);
void    setEnrichModel(const String& model);

// ── GitHub / Obsidian vault ──────────────────────────────────────────────────
String  githubToken();
String  githubRepo();
String  githubBranch();
String  githubDir();
bool    githubEnabled();
bool    githubAiEnrich();
bool    hasGithub();

bool    setGithubToken(const String& token);
bool    setGithubRepo(const String& ownerRepo);
bool    setGithubBranch(const String& branch);
bool    setGithubDir(const String& dir);
void    setGithubEnabled(bool on);
void    setGithubAiEnrich(bool on);

// ── Touch behaviour ──────────────────────────────────────────────────────────
// idleTouchRecord(): when true, tapping the idle screen starts a recording.
// Default false — prevents accidental pocket recordings.
bool    idleTouchRecord();
void    setIdleTouchRecord(bool on);

// ── Note numbering ────────────────────────────────────────────────────────────
// claimNoteNumber(): durably reserves the next note number and returns it.
// Called BEFORE a recording opens its file, so the number is spent even if the
// take never completes.  Deriving it from the index instead meant an orphaned
// note (one that was written but never added to index.csv) handed its number
// back, and the next recording wrote over it.
// seedIfMissing seeds the counter on first use after an upgrade, so numbering
// continues past whatever is already on the card.
int     claimNoteNumber(uint32_t seedIfMissing);


// ── Stay awake ───────────────────────────────────────────────────────────────
// stayAwake(): when true the device never deep-sleeps, which keeps the
// USB-Serial/JTAG peripheral (and therefore esptool) alive.  Deep sleep cuts
// that PHY, and on a board that keeps its own power latched on by the battery
// the port stays dead until someone presses a button — see checkAutoSleep().
// Default false.  This drains the pack when left on, so it is a debugging aid,
// not a mode to live in.
bool    stayAwake();
void    setStayAwake(bool on);
bool    alwaysOnMode();
bool    setAlwaysOnMode(bool on);


// ── Minimum recording threshold ──────────────────────────────────────────────
// 0 = off (keep all recordings regardless of length)
// >0 = discard recordings shorter than this many seconds
// Valid user-selectable values: 0 (off), 1, 2, 5
uint8_t minRecSecs();
void    setMinRecSecs(uint8_t secs);

void    factoryReset();
void    resetWifi();   // erases ssid + pass only; leaves keys intact
void    resetKeys();   // erases all API/service keys; leaves WiFi intact

}  // namespace cfg
