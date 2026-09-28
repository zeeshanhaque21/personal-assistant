#!/usr/bin/env bash
# Fetches the native libraries and JNI classes :core needs into app/android/core/.
#
# :core is an Android *library* module, so it cannot declare a direct local .aar dependency
# (AGP: "Direct local .aar file dependencies are not supported when building an AAR"). Both third-party
# runtimes are therefore unpacked once into tracked-source shapes:
#
#   sherpa-onnx-1.13.8.aar  -> libs/sherpa-onnx-classes.jar  + src/main/jniLibs/arm64-v8a/libsherpa*.so,
#                                                                                libonnxruntime.so
#   litert-api-2.2.0.aar    -> libs/litert-api-classes.jar   + src/main/jniLibs/arm64-v8a/liblitert_jni.so
#   litert-2.2.0.aar        -> src/main/jniLibs/arm64-v8a/libLiteRt*.so
#   litertlm-android-0.17.1.aar -> libs/litertlm-classes.jar + src/main/jniLibs/arm64-v8a/liblitertlm_jni.so
#   LiteRT-LM v0.17.1 prebuilt/android_arm64 -> src/main/jniLibs/arm64-v8a/libLiteRtOpenCl*.so
#
# The litert-api classes come from Maven (com.google.ai.edge.litert:litert-api) with its own
# liblitert_jni.so; the runtime libLiteRt*.so comes from the litert AAR. Shipping both
# AARs as modules fails AGP 9's duplicate-namespace check (both declare package="com.google.ai.edge.litert").
#
# Everything fetched here is gitignored. Both upstream projects publish no digest, so each sha256 below was
# recorded once after download and is pinned. An empty or missing hash is a failure, never a match.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
libs="$here/libs"
jni="$here/src/main/jniLibs/arm64-v8a"
mkdir -p "$libs" "$jni"

verify() {
  local file="$1" want="$2" name="$3" got
  got="$(shasum -a 256 "$file" | cut -d' ' -f1)"
  if [[ -z "$want" || "$got" != "$want" ]]; then
    echo "sha256 mismatch for $name: got $got, want $want" >&2
    rm -f "$file"
    return 1
  fi
  echo "verified $name sha256 $got"
}

fetch() { # url outfile want-sha
  local url="$1" out="$2" want="$3"
  if [[ -f "$out" ]]; then
    local got
    got="$(shasum -a 256 "$out" | cut -d' ' -f1)"
    if [[ -n "$want" && "$got" == "$want" ]]; then
      return 0
    fi
    rm -f "$out"
  fi
  aria2c -c -x16 -s16 --auto-file-renaming=false --allow-overwrite=false --summary-interval=0 \
    -d "$(dirname "$out")" -o "$(basename "$out")" "$url"
}

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# ---- sherpa-onnx -----------------------------------------------------------------------------------------
SHERPA_AAR="sherpa-onnx-1.13.8.aar"
SHERPA_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-1.13.8.aar"
# Recorded 2026-09-25 from the release asset above (no upstream digest published).
SHERPA_AAR_SHA="633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"

fetch "$SHERPA_URL" "$libs/$SHERPA_AAR" "$SHERPA_AAR_SHA"
verify "$libs/$SHERPA_AAR" "$SHERPA_AAR_SHA" "libs/$SHERPA_AAR"

rm -rf "$work/sherpa" && mkdir -p "$work/sherpa"
unzip -o -q "$libs/$SHERPA_AAR" 'classes.jar' 'jni/arm64-v8a/*' -d "$work/sherpa"
cp "$work/sherpa/classes.jar" "$libs/sherpa-onnx-classes.jar"
verify "$libs/sherpa-onnx-classes.jar" "8af5aa647494ec9cb6596959d6d20864377cf4a9dedf1c1b178d936bfb7cea95" \
  "libs/sherpa-onnx-classes.jar"
while IFS=: read -r want name; do
  cp "$work/sherpa/jni/arm64-v8a/$name" "$jni/$name"
  verify "$jni/$name" "$want" "jniLibs/arm64-v8a/$name"
done <<'EOF'
33847ad43bffe204699fd4a27f7f3603452a8cdaf2f9a44983a0bc31ffcf2da1:libonnxruntime.so
c85e2382e2ca12b0513826be926eaccfea896b4cbf568182e287671ba526f80d:libsherpa-onnx-c-api.so
5eabb2bcf5a8af66aeab37431c09fab4a9c65cdebf02bd7e50f8c589044bd70e:libsherpa-onnx-cxx-api.so
3c6492ea91ea68fd3b72b9495efdde6dd913f6b58c387e3b07389cf335f4d26f:libsherpa-onnx-jni.so
EOF

# ---- LiteRT API (Kotlin classes + liblitert_jni.so) ------------------------------------------------------
LITERT_VERSION="2.2.0"
LITERT_API_AAR="litert-api-$LITERT_VERSION.aar"
LITERT_API_URL="https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert/litert-api/$LITERT_VERSION/litert-api-$LITERT_VERSION.aar"
# Recorded 2026-09-25.
LITERT_API_SHA="b785714414d7af54ad1e8f4a40a382f2809b538b88a2246dcdeb9039394bc38d"

fetch "$LITERT_API_URL" "$libs/$LITERT_API_AAR" "$LITERT_API_SHA"
verify "$libs/$LITERT_API_AAR" "$LITERT_API_SHA" "libs/$LITERT_API_AAR"

rm -rf "$work/api" && mkdir -p "$work/api"
unzip -o -q "$libs/$LITERT_API_AAR" 'classes.jar' 'jni/arm64-v8a/*' -d "$work/api"
cp "$work/api/classes.jar" "$libs/litert-api-classes.jar"
verify "$libs/litert-api-classes.jar" "223375a87f63207a77c1e64280f59559a2303be8e190ae555b68a0d574122603" \
  "libs/litert-api-classes.jar"
cp "$work/api/jni/arm64-v8a/liblitert_jni.so" "$jni/liblitert_jni.so"
verify "$jni/liblitert_jni.so" "329167c4a999b64ebfd7189ebd6d49b5b6da0419e84da6448e18a3c5d1942feb" \
  "jniLibs/arm64-v8a/liblitert_jni.so"

# ---- LiteRT runtime (libLiteRt*.so) ----------------------------------------------------------------------
LITERT_AAR="litert-$LITERT_VERSION.aar"
LITERT_URL="https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert/litert/$LITERT_VERSION/litert-$LITERT_VERSION.aar"
LITERT_SHA="624518d72f8a249711a19e9901f480e74f823ca7818260a739cb2c023024807c"

fetch "$LITERT_URL" "$libs/$LITERT_AAR" "$LITERT_SHA"
verify "$libs/$LITERT_AAR" "$LITERT_SHA" "libs/$LITERT_AAR"

rm -rf "$work/litert" && mkdir -p "$work/litert"
unzip -o -q "$libs/$LITERT_AAR" 'jni/arm64-v8a/*' -d "$work/litert"
while IFS=: read -r want name; do
  cp "$work/litert/jni/arm64-v8a/$name" "$jni/$name"
  verify "$jni/$name" "$want" "jniLibs/arm64-v8a/$name"
done <<'EOF'
97355a36cb8ac7628cf407773291e98da79f3ef184cc43cb0e57dedf5f0c0637:libLiteRt.so
7c63d606a48e9479499c012f6732623f9e6fc26250c5bdf6724af205d73eb0fb:libLiteRtClGlAccelerator.so
EOF

# ---- LiteRT-LM (LLM actions runtime: Kotlin classes + JNI + GPU accelerators) ---------------------------
#
# Same unpacking route as the two runtimes above rather than a Maven dependency on
# com.google.ai.edge.litertlm:litertlm-android, because the AAR does not contain the GPU accelerators at all
# (they are only published in the GitHub release's prebuilt/android_arm64/ directory), so a fetch step is
# required regardless; one mechanism for all three runtimes beats a hybrid. It also keeps :core off the AAR's
# transitive kotlinx-coroutines-android 1.11.0 upgrade (this module pins 1.10.2 via :app).
#
# The AAR's jni/arm64-v8a/liblitertlm_jni.so statically links the LiteRT runtime (no DT_NEEDED on libLiteRt.so),
# so the accelerators it dlopens at runtime must be ABI-compatible with that embedded copy -> both accelerator
# files come from the matching v0.17.1 tag.
#
# No .so name collision with the LiteRT 2.2.0 files above: the prebuilt directory ships no
# libLiteRtClGlAccelerator.so, so the 2.2.0 build of that file (used by the diarizer) stays the only one in
# the APK. libLiteRtGpuAccelerator/WebGpu/dawn are deliberately NOT shipped (they need the WebGPU path; the
# Note 10+ exposes libOpenCL.so via /vendor/etc/public.libraries.txt, so OpenCL is the GPU backend).
LITERTLM_VERSION="0.17.1"
LITERTLM_AAR="litertlm-android-$LITERTLM_VERSION.aar"
LITERTLM_URL="https://dl.google.com/dl/android/maven2/com/google/ai/edge/litertlm/litertlm-android/$LITERTLM_VERSION/litertlm-android-$LITERTLM_VERSION.aar"
# Recorded 2026-09-27 from the release artifact above.
LITERTLM_AAR_SHA="a8aeaa6b128e9b0f1c7fe5e620932a7030cfff1ac9c0dc133d8c79711de5cf4d"

fetch "$LITERTLM_URL" "$libs/$LITERTLM_AAR" "$LITERTLM_AAR_SHA"
verify "$libs/$LITERTLM_AAR" "$LITERTLM_AAR_SHA" "libs/$LITERTLM_AAR"

rm -rf "$work/litertlm" && mkdir -p "$work/litertlm"
unzip -o -q "$libs/$LITERTLM_AAR" 'classes.jar' 'jni/arm64-v8a/liblitertlm_jni.so' -d "$work/litertlm"
cp "$work/litertlm/classes.jar" "$libs/litertlm-classes.jar"
verify "$libs/litertlm-classes.jar" "47c0de5858be5e068f4784bee22c523e8acbd8aa00033154f78dc09138453ac5" \
  "libs/litertlm-classes.jar"
cp "$work/litertlm/jni/arm64-v8a/liblitertlm_jni.so" "$jni/liblitertlm_jni.so"
verify "$jni/liblitertlm_jni.so" "44f900f3ea6c5224f3395c1548dfa7e825f4412ba3833f994c5c306831a57086" \
  "jniLibs/arm64-v8a/liblitertlm_jni.so"

# GPU (OpenCL) accelerators, from the release tag that matches the JNI above. media.githubusercontent.com
# serves the raw LFS bytes; upstream publishes no digest, so each sha256 was recorded once after download.
LITERTLM_PREBUILT="https://media.githubusercontent.com/media/google-ai-edge/LiteRT-LM/v$LITERTLM_VERSION/prebuilt/android_arm64"
while IFS=: read -r want name; do
  fetch "$LITERTLM_PREBUILT/$name" "$libs/$name" "$want"
  verify "$libs/$name" "$want" "libs/$name"
  cp "$libs/$name" "$jni/$name"
  verify "$jni/$name" "$want" "jniLibs/arm64-v8a/$name"
done <<'EOF'
b9c1176991157cb6e801bc96ef2c5abbb2b7fcdcad45db3b3333b5fccb955be1:libLiteRtOpenClAccelerator.so
4993295bbf6ae0bb0f8fd1c5621595dd0e00876231aa348b11dc624146000a0a:libLiteRtTopKOpenClSampler.so
EOF

echo "core native libs ready"
