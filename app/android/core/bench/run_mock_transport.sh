#!/usr/bin/env bash
# Runs validation B: mock device server + the phone's transfer instrumentation test.
# One foreground command; the server is always killed on exit.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
TOKEN="${MOCK_DEVICE_TOKEN:?Set MOCK_DEVICE_TOKEN to the 64-hex mock bearer}"
PORT=8099
LOG="$REPO/app/android/bench/app-pipeline/logs/mock_device.log"
MAC_IP="$(ipconfig getifaddr en0)"
echo "MAC_IP=$MAC_IP"

cd "$REPO"
python3 tools/mock_device.py --wav bench/data/pyannote_sample.wav --token "$TOKEN" \
  --port "$PORT" --bind "$MAC_IP" --duplicate 3 --truncate-note 2 > "$LOG" 2>&1 &
MOCK=$!
trap 'kill $MOCK 2>/dev/null' EXIT

ready=0
for i in $(seq 1 30); do
  code="$(curl -s -m 2 -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "http://$MAC_IP:$PORT/api/v1/info" || true)"
  if [ "$code" = "200" ]; then ready=1; echo "server ready after ${i}s"; break; fi
  sleep 1
done
if [ "$ready" != "1" ]; then echo "server never became ready"; exit 1; fi

export JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SERIAL="${ANDROID_SERIAL:-RF8MA3AWAGZ}"
cd "$REPO/app/android"
./gradlew :core:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=app.notebuddy.core.MockDeviceTransportTest \
  -Pandroid.testInstrumentationRunnerArguments.mock_host="$MAC_IP:$PORT" \
  -Pandroid.testInstrumentationRunnerArguments.mock_token="$TOKEN" \
  --console=plain 2>&1 | grep -E "FAILED|PASSED|tests completed|BUILD|NoteBuddyMock|> Task :core:connectedDebugAndroidTest" | tail -30
echo "--- mock server log"
cat "$LOG"
