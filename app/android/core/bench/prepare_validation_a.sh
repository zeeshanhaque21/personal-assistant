#!/usr/bin/env bash
# Validation A prepare: install the androidTest APK, then run one test to let the app create
# (and own) its external bench dirs, so adb push lands inside an app-traversable tree.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy.core.test
RUNNER="$PKG/androidx.test.runner.AndroidJUnitRunner"
EXT="/sdcard/Android/data/$PKG/files"

export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SERIAL="$SERIAL"
ADB="$ANDROID_HOME/platform-tools/adb"

cd "$REPO/app/android"
echo "=== install ==="
./gradlew :core:installDebugAndroidTest --console=plain 2>&1 | grep -E "BUILD|FAILED" | tail -3

echo "=== prepare run (creates app-owned dirs) ==="
"$ADB" -s "$SERIAL" shell am instrument -w -e class app.notebuddy.core.PipelineBenchTest#transcribeSample \
  -e models_dir "$EXT/models" -e input_dir "$EXT/bench/in" \
  "$RUNNER" 2>&1 | tail -4

echo "=== dirs after prepare ==="
"$ADB" -s "$SERIAL" shell "ls -la $EXT/ $EXT/bench $EXT/models 2>&1"
