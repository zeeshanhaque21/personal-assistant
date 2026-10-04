#pragma once
#include <Arduino.h>
#include "recording_context.h"

// Device-side recording-context store.
//
// The device has no GPS, so this is entirely phone-supplied.  It holds the
// latest authenticated context update in NVS (surviving deep sleep, reboot and
// cold power), and freezes a snapshot into each note's .meta at recording start.
//
// Ownership rule (see firmware/note-buddy/CLAUDE.md): SD writes and metadata
// changes stay on the application owner.  The BLE/Wi-Fi receive paths only
// enqueue raw JSON; the application owner parses, validates and stores it, so
// no capture-metadata mutation ever happens in a callback.
namespace ctxstore {

// True once the NVS namespace opened successfully.  A caller that needs to
// distinguish "no context stored" from "storage unavailable" checks this, so an
// unopened namespace is never reported as an empty store.
bool ready();

// Parse and validate one context-update JSON body, then persist it to NVS.
// Returns true only when the update was accepted AND durably written and read
// back: a failed or half-finished NVS write returns false, so the caller never
// ACKs context that is not actually stored.  Never called from a NimBLE
// callback: the command is queued, like every other phone command.
bool applyUpdate(const String& jsonBody);

// The current context, for status/debug.  [out] is zeroed when nothing is stored.
recctx::Context current();

// True once any usable context has been stored.
bool hasContext();

// Snapshot the current context into the given note's .meta file.  Called at
// recording start (manual, phone-triggered and always-on segment open), NOT at
// finalize or sync time.  A no-op when no context is stored, so legacy notes
// keep no context keys.  [clockTrusted] is the device's own clock trust at the
// moment the segment opened: false after a flat-RTC cold boot, which keeps the
// start time honest instead of serving a stale phone-gather instant.
void snapshotToNote(int num, uint32_t startUnix, bool clockTrusted);

// Unix seconds of the last accepted context sync, 0 when unknown.
uint32_t lastSyncUnix();

}  // namespace ctxstore
