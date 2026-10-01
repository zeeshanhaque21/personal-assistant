// Host test for the firmware WAV header repair (wav_header.h).  No Arduino or
// ESP-IDF dependency, so it builds and runs on the Mac:
//
//   cc -std=c++17 -Wall -Wextra -o /tmp/wavrepair \
//      firmware/note-buddy/tools/wav_header_test.cpp && /tmp/wavrepair
//
// It exercises the pure repair logic; wavrepair_file.c does the same on a real
// file, which is what proves the truncated-WAV case end to end.
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include "../note_buddy/src/app/wav_header.h"

static int fails = 0, ran = 0;
#define CHECK(cond, ...) do { ran++; if (!(cond)) { fails++; printf("FAIL: "); printf(__VA_ARGS__); printf("\n"); } } while (0)

static uint32_t rd32(const uint8_t* p) { uint32_t v; memcpy(&v, p, 4); return v; }

int main() {
  uint8_t hdr[44], out[44];
  const uint32_t MIN5 = 16000u * 2u * 300u;   // 5 min of mono s16 @16 kHz

  // 1. Power cut mid-recording: on-disk header still says 5 min, file has 100 s.
  uint32_t actual = 16000u * 2u * 100u;
  wavBuildHeader(hdr, 16000, MIN5);
  bool changed = wavHeaderFix(hdr, 44 + actual, out);
  CHECK(changed, "truncated file not detected");
  CHECK(rd32(out + 4) == actual + 36, "riff size wrong: %u", rd32(out + 4));
  CHECK(rd32(out + 40) == actual, "data size wrong: %u", rd32(out + 40));
  CHECK(memcmp(out + 12, "fmt ", 4) == 0 && memcmp(out + 36, "data", 4) == 0, "chunk ids clobbered");
  CHECK(rd32(out + 16) == 16, "fmt chunk size corrupted: %u", rd32(out + 16));

  // 2. Header never written (crash right after create): all-zero 44 bytes.
  memset(hdr, 0, 44);
  changed = wavHeaderFix(hdr, 44 + 5000, out);
  CHECK(changed, "blank header not repaired");
  uint8_t canon[44]; wavBuildHeader(canon, 16000, 5000);
  CHECK(memcmp(out, canon, 44) == 0, "blank repair != canonical header");
  CHECK(rd32(out + 24) == 16000 && rd32(out + 28) == 32000, "sample/byte rate wrong");

  // 3. Header already correct -> no rewrite.
  wavBuildHeader(hdr, 16000, MIN5);
  memcpy(out, hdr, 44);
  changed = wavHeaderFix(hdr, 44 + MIN5, out);
  CHECK(!changed, "correct header reported as stale");
  CHECK(memcmp(out, hdr, 44) == 0, "correct header modified");

  // 4. Only the RIFF size stale (crash between the two fields) -> patched.
  wavBuildHeader(hdr, 16000, MIN5);
  uint32_t bad = MIN5 + 36 + 999;
  memcpy(hdr + 4, &bad, 4);
  changed = wavHeaderFix(hdr, 44 + MIN5, out);
  CHECK(changed, "half-written header not repaired");
  CHECK(rd32(out + 4) == MIN5 + 36 && rd32(out + 40) == MIN5, "half-write repair wrong");

  // 5. Foreign WAV (44.1 kHz stereo, 16-bit) must be left alone.
  wavBuildHeader(hdr, 44100, MIN5);
  uint16_t ch2 = 2, ba4 = 4;
  memcpy(hdr + 22, &ch2, 2); memcpy(hdr + 32, &ba4, 2);
  memcpy(out, hdr, 44);
  changed = wavHeaderFix(hdr, 44 + MIN5 + 777, out);
  CHECK(!changed && memcmp(out, hdr, 44) == 0, "foreign WAV rewritten");

  // 6. RIFF WAV with an extra chunk before data -> not our layout, untouched.
  wavBuildHeader(hdr, 16000, MIN5);
  memcpy(hdr + 36, "LIST", 4);
  memcpy(out, hdr, 44);
  changed = wavHeaderFix(hdr, 44 + MIN5, out);
  CHECK(!changed && memcmp(out, hdr, 44) == 0, "chunked WAV rewritten");

  // 7. Not a RIFF file (e.g. mp3 dropped in) -> untouched.
  memset(hdr, 0xAA, 44);
  changed = wavHeaderFix(hdr, 44 + 12345, out);
  CHECK(!changed, "non-RIFF file rewritten");

  // 8. Too short to hold a header -> untouched.
  memset(hdr, 0, 44);
  changed = wavHeaderFix(hdr, 10, out);
  CHECK(!changed, "sub-header file rewritten");

  // 9. 12 h: 16 kHz mono s16 = 1,382,400,000 data bytes, 1.38 GB. uint32 holds it
  //    (4,294,967,295 max) and the +36 RIFF size does not overflow.
  uint32_t data12h = 16000u * 2u * 3600u * 12u;
  CHECK(data12h == 1382400000u, "12 h byte count wrong: %u", data12h);
  wavBuildHeader(hdr, 16000, MIN5);
  changed = wavHeaderFix(hdr, 44 + data12h, out);
  CHECK(changed, "12 h file not repaired");
  CHECK(rd32(out + 4) == data12h + 36, "12 h riff overflow: %u", rd32(out + 4));
  CHECK(rd32(out + 40) == data12h, "12 h data size wrong: %u", rd32(out + 40));
  CHECK(rd32(out + 4) > rd32(out + 40), "riff must exceed data");
  // Duration implied by the repaired data size = 12 h exactly.
  CHECK(rd32(out + 40) / (16000u * 2u) == 43200u, "12 h duration wrong");

  // 10. Round trip: repaired header is byte-identical to the canonical builder.
  wavBuildHeader(canon, 16000, data12h);
  CHECK(memcmp(out, canon, 44) == 0, "12 h repair != canonical header");

  // 11. Cloud STT upload limit: the device must skip notes it cannot upload
  //     instead of retrying a doomed multipart POST forever.
  CHECK(WHISPER_MAX_BYTES < 25UL * 1024UL * 1024UL, "upload budget leaves no room for multipart");
  CHECK(WHISPER_MAX_BYTES > 24UL * 1024UL * 1024UL, "upload budget needlessly small");
  CHECK(!wavTooLongForUpload(44u + MIN5), "5 min note wrongly skipped");
  CHECK(!wavTooLongForUpload(44u + 16000u * 2u * 780u), "13 min note wrongly skipped");   // 24.96 MB
  CHECK(!wavTooLongForUpload(WHISPER_MAX_BYTES), "note exactly at the limit wrongly skipped");
  CHECK(wavTooLongForUpload(WHISPER_MAX_BYTES + 1), "note past the limit not skipped");
  CHECK(wavTooLongForUpload(25UL * 1024UL * 1024UL), "25 MB upload not skipped");
  CHECK(wavTooLongForUpload(44u + data12h), "12 h note not skipped");
  CHECK(!wavTooLongForUpload(0), "empty file wrongly skipped");

  printf("%d checks, %d failures\n", ran, fails);
  return fails ? 1 : 0;
}
