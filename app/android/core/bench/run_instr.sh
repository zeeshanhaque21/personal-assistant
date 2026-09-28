#!/usr/bin/env bash
# Run one instrumented test class/method on the Note 10+ and print its NoteBuddyDiarTest log lines plus the result.
# Usage: run_instr.sh <class#method> [extra -e args...]
set -uo pipefail
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
export ANDROID_HOME=$HOME/Library/Android/sdk
ADB="$ANDROID_HOME/platform-tools/adb"
N='RF8MA3AWAGZ'
TARGET="${1:?usage: run_instr.sh <class#method> [args]}"
shift || true
RUNNER=app.notebuddy.core.test/androidx.test.runner.AndroidJUnitRunner
"$ADB" -s "$N" logcat -c
echo "=== am instrument -e class $TARGET $* ==="
"$ADB" -s "$N" shell am instrument -w -e class "$TARGET" "$@" "$RUNNER" 2>&1 | tail -25
echo "=== logcat NoteBuddyDiarTest ==="
"$ADB" -s "$N" logcat -d -s NoteBuddyDiarTest 2>/dev/null | tail -30
