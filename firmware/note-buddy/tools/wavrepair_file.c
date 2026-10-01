// Host mirror of repairWavHeaders(): the same open/read/seek/write sequence the
// firmware runs at boot, on a real file.  This is what proves the truncated-WAV
// repair end to end; the result is verifiable with Python's `wave` module.
//
//   cc -std=c11 -Wall -Wextra -o /tmp/wavrepair_file \
//      firmware/note-buddy/tools/wavrepair_file.c && /tmp/wavrepair_file f.wav
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include "../note_buddy/src/app/wav_header.h"

int main(int argc, char** argv) {
  if (argc < 2) { fprintf(stderr, "usage: %s file.wav\n", argv[0]); return 2; }
  FILE* f = fopen(argv[1], "r+");
  if (!f) { perror("open r+"); return 1; }
  fseek(f, 0, SEEK_END);
  long size = ftell(f);
  uint8_t onDisk[44], hdr[44];
  fseek(f, 0, SEEK_SET);
  if (size < 44 || fread(onDisk, 1, 44, f) != 44) { fclose(f); return 1; }
  if (!wavHeaderFix(onDisk, (uint32_t)size, hdr)) { printf("no repair needed\n"); fclose(f); return 0; }
  fseek(f, 0, SEEK_SET);
  size_t w = fwrite(hdr, 1, 44, f);
  fflush(f);
  fclose(f);
  printf("repaired %s: %ld bytes, wrote %zu\n", argv[1], size, w);
  return w == 44 ? 0 : 1;
}
