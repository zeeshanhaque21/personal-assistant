#!/usr/bin/env bash
# Upload an Note Buddy app image over Wi-Fi to a running device.
#
# Usage: tools/fw-ota.sh [path/to/note_buddy.ino.bin]
#   Default image: firmware-logs/build/note_buddy.ino.bin
#
# Reads DEVICE_IP and DEVICE_TOKEN from .secrets/device.env (gitignored).
# The token is never printed.  After the upload the device reboots; this script
# waits for it to come back and prints its version from GET /api/v1/info.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="$REPO/.secrets/device.env"
IMG="${1:-$REPO/firmware-logs/build/note_buddy.ino.bin}"

if [ ! -f "$ENV_FILE" ]; then
  echo "ERROR: $ENV_FILE missing (need DEVICE_IP and DEVICE_TOKEN)" >&2
  exit 1
fi
if [ ! -f "$IMG" ]; then
  echo "ERROR: image not found: $IMG" >&2
  exit 1
fi

# shellcheck disable=SC1090
set -a; . "$ENV_FILE"; set +a
: "${DEVICE_IP:?DEVICE_IP not set in $ENV_FILE}"
: "${DEVICE_TOKEN:?DEVICE_TOKEN not set in $ENV_FILE}"

SHA=$(shasum -a 256 "$IMG" | awk '{print $1}')
SIZE=$(wc -c < "$IMG" | tr -d ' ')
echo "image : $IMG"
echo "bytes : $SIZE"
echo "sha256: $SHA"

BASE="http://$DEVICE_IP"
AUTH="Authorization: Bearer $DEVICE_TOKEN"

echo
echo "before:"
curl -fsS --max-time 8 "$BASE/api/v1/info" -H "$AUTH" || {
  echo "ERROR: device not reachable at $BASE" >&2; exit 1; }
echo

echo
echo "uploading..."
RESP=$(curl -sS --max-time 180 -X POST "$BASE/api/v1/ota" \
  -H "$AUTH" \
  -H "Content-Type: application/octet-stream" \
  -H "X-Firmware-SHA256: $SHA" \
  --data-binary "@$IMG" \
  -w '\n%{http_code}')
CODE=$(printf '%s' "$RESP" | tail -n1)
BODY=$(printf '%s' "$RESP" | sed '$d')
echo "http  : $CODE"
echo "body  : $BODY"
if [ "$CODE" != "200" ]; then
  echo "ERROR: OTA rejected (http $CODE)" >&2
  exit 1
fi

echo
echo "waiting for reboot..."
sleep 6
for i in $(seq 1 30); do
  if OUT=$(curl -fsS --max-time 5 "$BASE/api/v1/info" -H "$AUTH" 2>/dev/null); then
    echo "after :"
    printf '%s\n' "$OUT"
    exit 0
  fi
  sleep 2
done
echo "ERROR: device did not come back within 60 s" >&2
exit 1
