#!/usr/bin/env bash
# Streaming-diarization measurement driver (P0). One run = one invocation: force-stop, start the probe
# service, poll for its JSON, pull it, print a trimmed summary. Temperature is logged before and after.
#
#   ./measure.sh load  conv_005_a          # model load only -> the PSS baseline
#   ./measure.sh stream conv_180_a         # streaming only, bounded memory
#   ./measure.sh both  conv_030_a 900      # parity on the first 900 s
set -euo pipefail
cd "$(dirname "$0")"
DEV="${DEV:-adb-RF8MA3AWAGZ-uOeNNA._adb-tls-connect._tcp}"
EXT=/sdcard/Android/data/app.notebuddy/files/probe
OUT=data
mkdir -p "$OUT"

adb_() { adb -s "$DEV" "$@"; }
temp() { adb_ shell dumpsys battery | awk '/temperature/{printf "%.1f", $2/10}'; }

mode="$1"; name="$2"; maxsec="${3:-0}"
adb_ shell am force-stop app.notebuddy
adb_ shell "rm -f $EXT/diarstream-$name-$mode.json $EXT/diarstream-$name-$mode.log"
adb_ logcat -c
t_start=$(temp)
adb_ shell "am start-foreground-service -n app.notebuddy/app.notebuddy.core.probe.DiarStreamProbeService \
    --es wav $name --es mode $mode --ei max_sec ${maxsec%.*}" >/dev/null
i=0
while [ "$i" -lt 5400 ]; do
  adb_ shell "test -f $EXT/diarstream-$name-$mode.json" 2>/dev/null && break || true
  sleep 10
  i=$((i + 10))
done
t_end=$(temp)
adb_ pull "$EXT/diarstream-$name-$mode.json" "$OUT/diarstream-$name-$mode.json" >/dev/null
adb_ pull "$EXT/diarstream-$name-$mode.log" "$OUT/" >/dev/null 2>&1 || true
adb_ logcat -d -s NoteBuddyDiarStream:* >"$OUT/$name-$mode.logcat.txt" || true
/usr/bin/python3 - "$OUT/diarstream-$name-$mode.json" "$t_start" "$t_end" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
p = d.get("parity") or {}
tr = d.get("trace") or []  # [elapsedSec, pssKb, javaHeapKb]
slope = float("nan")
if len(tr) > 4:
    xs = [r[0] / 60.0 for r in tr]   # seconds -> minutes
    ys = [r[1] / 1024.0 for r in tr]  # kb -> MB
    n = len(xs)
    mx, my = sum(xs) / n, sum(ys) / n
    den = sum((x - mx) ** 2 for x in xs)
    slope = sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / den if den else float("nan")
steady = sorted(r[1] for r in tr[len(tr) // 2:]) if len(tr) > 3 else []
print(
    f"{d['name']:<12} {d['mode']:<7} {d['config']:<9} {d['wavSec']/60:6.1f}min "
    f"off={d['offlineMs']/1000:8.1f}s stream={d['streamMs']/1000:8.1f}s rtf={d['rtfStream']:6.3f} "
    f"steps={d['streamSteps']:>5} runs={d['streamRuns']:>5} vmhwm={d['peakVmHwmKb']/1024:7.1f}MB "
    f"pss={d['peakPssKb']/1024:7.1f}MB final={d['finalPssKb']/1024:7.1f}MB heap={d['peakHeapKb']/1024:6.1f}MB "
    f"win={d['peakWindowSamples']/16000:5.2f}s emb={d['peakEmbeds']:>4} "
    f"slope={slope:+.3f}MB/min agree={d.get('extractorAgrees')} temp={sys.argv[2]}-{sys.argv[3]}C"
)
if steady:
    print(f"  trace n={len(tr)} first={tr[0][1]/1024:.0f}MB last={tr[-1][1]/1024:.0f}MB "
          f"steadyMin={min(steady)/1024:.0f}MB steadyMax={max(steady)/1024:.0f}MB "
          f"steadySpread={100*(max(steady)-min(steady))/min(steady):.2f}%")
if p:
    print("  parity " + json.dumps(p))
PY
