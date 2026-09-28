#!/usr/bin/env bash
# Build + install the live app (package app.notebuddy) so the debug probe service exists in a normal app process.
set -o pipefail
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
export ANDROID_HOME=$HOME/Library/Android/sdk
export ANDROID_SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
LOG=app/android/core/bench/install_live_debug.log
{
  echo "=== gradle :app:installLiveDebug $(date) ==="
  ./app/android/gradlew -p app/android :app:installLiveDebug 2>&1
  echo "=== exit $? ==="
} | tee "$LOG"
