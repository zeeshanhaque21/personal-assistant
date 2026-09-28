#!/bin/zsh
# E2E helpers for the Note 10+ run. Usage:
#   e2e.sh shot NN-step     screenshot to docs/e2e/NN-step.png (720 px wide)
#   e2e.sh ui               list clickable/text nodes with tap centers
#   e2e.sh tap X Y          tap at device pixels
#   e2e.sh log [N]          last N NoteBuddy-relevant logcat lines
set -e
export ANDROID_SERIAL=RF8MA3AWAGZ
A=$HOME/Library/Android/sdk/platform-tools/adb
DIR=${0:A:h}
case $1 in
  shot)
    $A -s RF8MA3AWAGZ exec-out screencap -p > $DIR/$2.png
    sips -Z 1520 $DIR/$2.png >/dev/null
    echo $DIR/$2.png ;;
  ui)
    $A -s RF8MA3AWAGZ shell uiautomator dump /sdcard/ui.xml >/dev/null
    $A -s RF8MA3AWAGZ exec-out cat /sdcard/ui.xml | python3 -c '
import re,sys
x=sys.stdin.read()
for m in re.finditer(r"<node [^>]*>", x):
    n=m.group(0)
    t=re.search(r" text=\"([^\"]*)\"",n).group(1)
    d=re.search(r"content-desc=\"([^\"]*)\"",n).group(1)
    c=re.search(r"clickable=\"(\w+)\"",n).group(1)
    b=[int(v) for v in re.findall(r"\d+",re.search(r"bounds=\"([^\"]*)\"",n).group(1))]
    if t or d or c=="true":
        print(("C " if c=="true" else "  ")+f"({(b[0]+b[2])//2},{(b[1]+b[3])//2}) {t!r} {d!r}")
' ;;
  tap)
    $A -s RF8MA3AWAGZ shell input tap $2 $3 ;;
  log)
    $A -s RF8MA3AWAGZ logcat -d -v time | grep -E " [VDIWEF]/NoteBuddy|E/AndroidRuntime|FATAL" | tail -${2:-40} ;;
esac
