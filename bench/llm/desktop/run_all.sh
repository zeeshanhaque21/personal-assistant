#!/bin/bash
# Both eval sets for the raw-text system-message form, one model at a time so the tokens/s numbers
# are not contended by a second engine. Every step resumes: the runner skips ids already present in
# its out file, so a crash only costs the case in flight.
#
#   text = `set_system_message(cfg, json.dumps(str))` - the form the app's data reaches the runtime
#          as (`LlmRuntime.kt` passes `systemInstruction` as a String, and the runtime unwraps the
#          JSON string argument to the same content string the template reads).
#
# The `parts` form (`{"role":"system","content":[...]}` verbatim, which is what the Android
# `Contents.of(String)` path emits *before* the runtime unwraps it) was dropped: MiniCPM5-2B aborts
# on it in its own chat template and Gemma 4 renders it identically to `text`, so it measures the
# encoding, not the model. See RESULTS.md "system message encoding".
#
# minicpm/minicpm8 need both patches (see prepare() in litertlm_desktop.py):
#   - model-type byte -> the runtime selects MiniCPM5's tool-call parser. Without it the model emits
#     `<function name="run_intent"><param ...>` and the parser returns zero calls.
#   - template repair -> `tojson(ensure_ascii=False)` is rejected by this build's minijinja
#     ("too many arguments (in template:6)").
# gemma needs neither.
set -u
cd /Users/zeeshanhaque/Projects/ai-tools/personal-assistant
D=bench/llm/desktop
PY=/usr/bin/python3
for m in ${MODELS:-minicpm gemma minicpm8 gemma4b}; do
  for s in snippets gallery; do
    ext=json; [ "$s" = gallery ] && ext=jsonl
    out=$D/out/$m-$s-text.$ext
    echo "=== $m $s text"
    $PY $D/litertlm_desktop.py --model $m --set $s --system-form text --out "$out" \
      --skill $D/skill_pinned.md \
      2>&1 | grep -viE "^W0000|^INFO:|^WARNING:|accelerator_registry|npu_registry"
  done
done
echo ALLDONE
