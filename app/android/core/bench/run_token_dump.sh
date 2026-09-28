#!/usr/bin/env bash
# Debug spike: install the androidTest APK and dump the raw sherpa tokens for the bench sample.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy.core.test
RUNNER="$PKG/androidx.test.runner.AndroidJUnitRunner"
INT="/data/data/$PKG/files"
LOG_DIR="$REPO/app/android/bench/app-pipeline/logs"

export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SERIAL="$SERIAL"
ADB="$ANDROID_HOME/platform-tools/adb"
mkdir -p "$LOG_DIR"

cd "$REPO/app/android"
echo "=== install ==="
./gradlew :core:installDebugAndroidTest --console=plain 2>&1 | grep -E "BUILD|FAILED" | tail -3

"$ADB" -s "$SERIAL" logcat -c

echo "=== run SttTokenDumpTest ==="
"$ADB" -s "$SERIAL" shell am instrument -w \
  -e class app.notebuddy.core.SttTokenDumpTest \
  -e models_dir "$INT/models" -e input_dir "$INT/bench/in" \
  "$RUNNER" 2>&1 | tail -8

echo "=== dump lines ==="
"$ADB" -s "$SERIAL" logcat -d -t 200 2>/dev/null | grep -E "NoteBuddyDump" | sed 's/.*NoteBuddyDump: //' | head -60
