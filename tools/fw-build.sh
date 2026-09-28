#!/usr/bin/env bash
# Build the Note Buddy ESP32-S3 firmware.
#
# Usage: tools/fw-build.sh [-D NAME] [-D NAME=VALUE]... [extra arduino-cli args]
#
# Pins the FQBN, PSRAM/flash/partition options and the custom partition table
# that the sketch requires.  -D defines are collected and forwarded to the
# compiler via compiler.cpp.extra_flags (arduino-cli has no bare -D flag).
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SKETCH="$REPO/firmware/note-buddy/note_buddy"
PARTITIONS="$SKETCH/partitions.csv"
BUILD_DIR="${FW_BUILD_DIR:-$REPO/firmware-logs/build}"

FQBN="esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M"

DEFINES=()
EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    -D) DEFINES+=("-D$2"); shift 2 ;;
    -D*) DEFINES+=("$1"); shift ;;
    *) EXTRA+=("$1"); shift ;;
  esac
done

mkdir -p "$BUILD_DIR"

BUILD_PROPS=(--build-property "build.custom_partitions=$PARTITIONS")
if [ ${#DEFINES[@]} -gt 0 ]; then
  BUILD_PROPS+=(--build-property "compiler.cpp.extra_flags=${DEFINES[*]}")
fi

exec arduino-cli compile \
  --fqbn "$FQBN" \
  --build-path "$BUILD_DIR" \
  "${BUILD_PROPS[@]}" \
  ${EXTRA+"${EXTRA[@]}"} \
  "$SKETCH"
