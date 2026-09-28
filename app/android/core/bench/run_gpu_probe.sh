#!/usr/bin/env bash
# Debug spike: probe the GPU diarization compile with each precision.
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
echo "=== run GpuProbeTest ==="
"$ADB" -s "$SERIAL" shell am instrument -w \
  -e class app.notebuddy.core.GpuProbeTest \
  -e models_dir "$INT/models" -e input_dir "$INT/bench/in" \
  "$RUNNER" 2>&1 | tail -6

echo "=== NoteBuddyGpu lines ==="
"$ADB" -s "$SERIAL" logcat -d 2>/dev/null | grep -E "NoteBuddyGpu|NoteBuddyDiar" | sed 's/.*NoteBuddy/NoteBuddy/' | head -40
