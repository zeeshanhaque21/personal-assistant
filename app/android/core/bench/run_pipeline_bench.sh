#!/usr/bin/env bash
# Validation A run only: assumes the APK is installed and models/WAV are already pushed.
# Runs the pipeline test, pulls outputs, prints device timings + battery.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy.core.test
RUNNER="$PKG/androidx.test.runner.AndroidJUnitRunner"
EXT="/sdcard/Android/data/$PKG/files"
LOG_DIR="$REPO/app/android/bench/app-pipeline/logs"
LATEST="$REPO/app/android/bench/app-pipeline/latest"
TEST="${1:-app.notebuddy.core.PipelineBenchTest}"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
mkdir -p "$LOG_DIR" "$LATEST"

echo "=== battery before ==="
"$ADB" -s "$SERIAL" shell dumpsys battery | grep -E 'level|temperature'

echo "=== run $TEST ==="
"$ADB" -s "$SERIAL" shell am instrument -w \
  -e class "$TEST" -e models_dir "$EXT/models" -e input_dir "$EXT/bench/in" \
  "$RUNNER" > "$LOG_DIR/validation_a_instrument.txt" 2>&1
echo "instrument exit: $?"
tail -8 "$LOG_DIR/validation_a_instrument.txt"

echo "=== pull outputs ==="
rm -rf "$LATEST/out"
"$ADB" -s "$SERIAL" pull "$EXT/bench/out" "$LATEST/out" 2>&1 | tail -2
ls -la "$LATEST/out" 2>/dev/null

echo "=== battery after ==="
"$ADB" -s "$SERIAL" shell dumpsys battery | grep -E 'level|temperature'
