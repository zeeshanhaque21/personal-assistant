// Blob codec spike: falsifier for the healthy-blob round-trip failure.
//
// The round-3.1 host binaries compiled clean but FAILED at runtime on the
// healthy-blob path (merge: blob round-trips/coords/flags/clear; persistence:
// good save/read, reboot, migration).  A failure shared by both binaries on the
// HEALTHY path points at the encoder/decoder boundary, not at the policy code.
//
// This spike isolates exactly that boundary.  It does two things:
//   1. "same input two ways": encodes the same Context and prints the raw bytes,
//      then decodes them, printing every decision the decoder actually made.
//   2. independent literal layout constraints: asserts the header offsets the
//      decoder MUST use (length at 4, payload at 6, crc at 6+plen) rather than
//      trusting the code's own constants - so a wrong constant is a finding, not
//      something the spike inherits.
//
// It prints an ENCODER view and a DECODER view of the identical byte buffer so a
// mismatch between the offset the encoder wrote and the offset the decoder read
// is visible on one screen.  Build/run (from firmware/note-buddy):
//   c++ -std=c++11 -Wall -Wextra -Werror \
//       tools/recording_context_blob_spike.cpp -o ../build/gauntlet-firmware/ctx-blob-spike \
//     && ../build/gauntlet-firmware/ctx-blob-spike
#include <stdio.h>
#include <string.h>
#include <stdint.h>

#include "../note_buddy/src/app/context_blob.h"

using namespace recctx;

static void hexDump(const char* tag, const uint8_t* p, size_t n) {
  printf("%s (%u bytes):", tag, (unsigned)n);
  for (size_t i = 0; i < n; ++i) {
    printf(" %02X", p[i]);
    if ((i + 1) % 8 == 0 && i + 1 < n) printf("\n            ");
  }
  printf("\n");
}

static const char* statusName(BlobStatus s) {
  switch (s) {
    case BlobStatus::Ok: return "Ok";
    case BlobStatus::NotPresent: return "NotPresent";
    case BlobStatus::DamagedKnown: return "DamagedKnown";
    case BlobStatus::ProtectedFuture: return "ProtectedFuture";
  }
  return "?";
}

// Independent literal constraints: what a reader of the format SPEC expects.
// These are deliberately written as raw numbers, not via BLOB_* constants, so
// the spike cannot inherit a wrong constant from the code under test.
static const size_t SPEC_LEN_OFF = 4;   // u16 payload length sits right after magic2+ver1+flags1
static const size_t SPEC_HDR     = 6;   // magic2 + ver1 + flags1 + len2
static const size_t SPEC_TRAILER = 4;   // crc32

static int failures = 0;
static void check(bool ok, const char* what) {
  printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
  if (!ok) failures++;
}

static Context makeFix() {
  Context c;
  c.present = true;
  c.version = CONTEXT_VERSION;
  c.hasTime = true;
  c.startedAtUtcMs = 1790400000000ULL;
  c.hasLocation = true;
  c.latitude = 34.0;
  c.longitude = -118.0;
  c.hasFixTime = true;
  c.locationFixUtcMs = 1790400000000ULL;
  c.hasAccuracy = true;
  c.accuracyMeters = 5.0f;
  c.approximate = true;
  return c;
}

static Context makeClear() {
  Context c;
  c.present = true;
  c.version = CONTEXT_VERSION;
  // no field groups set: an explicit clear-location blob.
  return c;
}

static void roundTrip(const char* name, const Context& src) {
  uint8_t buf[BLOB_MAX];
  memset(buf, 0, sizeof(buf));
  printf("\n=== %s ===\n", name);

  size_t n = encodeBlob(src, buf, sizeof(buf));
  printf("encoder produced %u bytes\n", (unsigned)n);
  if (n == 0) { check(false, "encode produced 0 bytes"); return; }
  hexDump("  raw", buf, n);

  // --- ENCODER view ---
  size_t lenAt   = SPEC_LEN_OFF;
  size_t hdrAt   = SPEC_HDR;
  uint16_t encLen = (uint16_t)(buf[SPEC_LEN_OFF] | (buf[SPEC_LEN_OFF + 1] << 8));
  uint32_t encCrc = (uint32_t)buf[n - 4] | ((uint32_t)buf[n - 3] << 8) |
                    ((uint32_t)buf[n - 2] << 16) | ((uint32_t)buf[n - 1] << 24);
  printf("  ENCODER view: magic=%02X%02X ver=%u flags=%u\n",
         buf[0], buf[1], buf[2], buf[3]);
  printf("  ENCODER view: lenField@%u=%u  hdr=%u  trailer=%u  total=%u  (hdr+len+trailer=%u)\n",
         (unsigned)lenAt, encLen, (unsigned)hdrAt, (unsigned)SPEC_TRAILER, (unsigned)n,
         (unsigned)(hdrAt + encLen + SPEC_TRAILER));
  printf("  ENCODER view: crc@%u=%08X\n", (unsigned)(n - 4), encCrc);

  // --- DECODER view: run the shipped decoder, print where it looked ---
  printf("  DECODER reads length at BLOB_LEN_OFF=%u (should be %u)\n",
         (unsigned)BLOB_LEN_OFF, (unsigned)SPEC_LEN_OFF);
  printf("  DECODER reads payload at BLOB_HEADER=%u (should be %u)\n",
         (unsigned)BLOB_HEADER, (unsigned)SPEC_HDR);

  Context got;
  BlobStatus st = decodeBlob(buf, n, got);
  printf("  DECODER result: %s\n", statusName(st));

  check(BLOB_LEN_OFF == SPEC_LEN_OFF, "encoder len offset == spec len offset (4)");
  check(BLOB_HEADER == SPEC_HDR, "payload start == spec payload start (6)");
  check(n == SPEC_HDR + encLen + SPEC_TRAILER, "total size == hdr+len+trailer");
  check(st == BlobStatus::Ok, "healthy blob decodes Ok");
  check(got.hasLocation == src.hasLocation && got.hasTime == src.hasTime,
        "presence fields survive the round trip");
  check(got.version == src.version, "version survives");
}

int main() {
  printf("context blob codec spike\n");
  printf("BLOB_MAX=%u\n", (unsigned)BLOB_MAX);
  roundTrip("populated fix", makeFix());
  roundTrip("empty clear", makeClear());
  printf("\n%s (%d failure%s)\n",
         failures == 0 ? "spike: ALL PASS" : "spike: FAILURES",
         failures, failures == 1 ? "" : "s");
  return failures == 0 ? 0 : 1;
}
