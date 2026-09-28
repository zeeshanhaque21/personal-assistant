#!/usr/bin/env bash
# Validation A: install the androidTest APK (keeps the internal filesDir models), run the real pipeline
# on the Pixel, pull the outputs, and score WER/DER on the Mac.
#
# Models + WAV live in the test package's INTERNAL filesDir (see push_models_internal.sh): adb-created
# external dirs are unreadable under scoped storage, and the app-owned internal dir survives a reinstall.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy.core.test
RUNNER="$PKG/androidx.test.runner.AndroidJUnitRunner"
INT="/data/data/$PKG/files"
LOG_DIR="$REPO/app/android/bench/app-pipeline/logs"
LATEST="$REPO/app/android/bench/app-pipeline/latest"
TEST="${1:-app.notebuddy.core.PipelineBenchTest#fullPipelineSample}"
NAME="${2:-pyannote_sample}"

export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SERIAL="$SERIAL"
ADB="$ANDROID_HOME/platform-tools/adb"
mkdir -p "$LOG_DIR" "$LATEST"

echo "=== battery before ==="
"$ADB" -s "$SERIAL" shell dumpsys battery | grep -E 'level|temperature'

cd "$REPO/app/android"
echo "=== install ==="
./gradlew :core:installDebugAndroidTest --console=plain > "$LOG_DIR/validation_a_install.log" 2>&1
echo "install exit: $?"

echo "=== run $TEST ==="
"$ADB" -s "$SERIAL" logcat -c
"$ADB" -s "$SERIAL" shell am instrument -w \
  -e class "$TEST" -e models_dir "$INT/models" -e input_dir "$INT/bench/in" \
  "$RUNNER" > "$LOG_DIR/validation_a_instrument.txt" 2>&1
echo "instrument exit: $?"
tail -8 "$LOG_DIR/validation_a_instrument.txt"

echo "=== engine log lines ==="
"$ADB" -s "$SERIAL" logcat -d 2>/dev/null | grep -E "NoteBuddyBench|NoteBuddyDiar" | sed 's/.*NoteBuddy/NoteBuddy/' | grep -vE "^\s+at |NoteBuddyDiar: com\." | head -20

echo "=== pull outputs ==="
rm -rf "$LATEST/$NAME" && mkdir -p "$LATEST/$NAME"
EXT="/sdcard/Android/data/$PKG/files"
"$ADB" -s "$SERIAL" pull "$EXT/bench/out/." "$LATEST/$NAME/" 2>&1 | tail -2

echo "=== metrics ==="
cat "$LATEST/$NAME/$NAME.json" 2>/dev/null

echo "=== battery after ==="
"$ADB" -s "$SERIAL" shell dumpsys battery | grep -E 'level|temperature'
