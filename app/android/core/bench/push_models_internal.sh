#!/usr/bin/env bash
# Pushes the STT + diarization models and the bench WAV into the test package's INTERNAL filesDir via run-as.
#
# Why run-as and not adb push: files pushed under /sdcard/Android/data/<pkg>/files are created by the `shell`
# uid, and under scoped storage the app cannot read them even inside its own external files dir (verified:
# `run-as <pkg> cat` gets EACCES). The internal filesDir is app-owned and survives a reinstall, so stream
# each file through `run-as sh -c 'cat > ...'` instead.
set -uo pipefail

REPO="/Users/zeeshanhaque/Projects/ai-tools/personal-assistant"
SERIAL=${ANDROID_SERIAL:-RF8MA3AWAGZ}
PKG=app.notebuddy.core.test
INT="/data/data/$PKG/files"

export ANDROID_HOME="$HOME/Library/Android/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"

PARA="$REPO/models/parakeet/sherpa/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"
NEM="$REPO/models/nemotron3-diar"

"$ADB" -s "$SERIAL" shell "run-as $PKG mkdir -p $INT/models $INT/bench/in $INT/bench/out"

push() {
  local src="$1" dest="$2"
  echo "push $dest ($(stat -f%z "$src") bytes)"
  "$ADB" -s "$SERIAL" shell "run-as $PKG sh -c 'cat > $INT/$dest'" < "$src" || echo "FAIL $dest"
}

push "$PARA/encoder.int8.onnx" "models/encoder.int8.onnx"
push "$PARA/decoder.int8.onnx" "models/decoder.int8.onnx"
push "$PARA/joiner.int8.onnx" "models/joiner.int8.onnx"
push "$PARA/tokens.txt" "models/tokens.txt"
push "$NEM/nemotron3_diar_frontend.tflite" "models/nemotron3_diar_frontend.tflite"
push "$NEM/nemotron3_diar_encoder_offline_fp16.tflite" "models/nemotron3_diar_encoder_offline_fp16.tflite"
push "$NEM/assets/frontend_mel128_257.bin" "models/frontend_mel128_257.bin"
push "$NEM/assets/hann400.bin" "models/hann400.bin"
push "$NEM/assets/silence_embeds.bin" "models/silence_embeds.bin"
push "$REPO/models/silero-vad/silero_vad.onnx" "models/silero_vad.onnx"
push "$REPO/bench/data/pyannote_sample.wav" "bench/in/pyannote_sample.wav"
[ -f "$REPO/bench/data/five_minute.wav" ] && push "$REPO/bench/data/five_minute.wav" "bench/in/five_minute.wav"

echo "=== internal filesDir ==="
"$ADB" -s "$SERIAL" shell "run-as $PKG ls -la $INT/models/ $INT/bench/in/"
