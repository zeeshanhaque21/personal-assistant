#!/usr/bin/env bash
# Force-recompile :core main + debug + androidTest and print any Kotlin errors.
set -o pipefail
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
export ANDROID_HOME=$HOME/Library/Android/sdk
LOG=app/android/core/bench/compile_check.log
{
  echo "=== compile $(date) ==="
  ./app/android/gradlew -p app/android \
    :core:compileDebugKotlin :core:compileDebugAndroidTestKotlin :core:compileDebugUnitTestKotlin \
    --rerun-tasks 2>&1
  echo "=== exit $? ==="
} > "$LOG" 2>&1
echo "rc=$?"
grep -cE '^e: ' "$LOG" | sed 's/^/kotlin_errors=/'
grep -E '^e: |BUILD SUCCESSFUL|BUILD FAILED' "$LOG" | head -40
