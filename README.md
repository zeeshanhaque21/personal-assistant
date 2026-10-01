# Note Buddy

A voice recorder you wear, and an Android app that turns what it hears into
something you can act on.

You press record on the pendant, talk, and it syncs to your phone. The phone
transcribes the audio, works out who spoke when, and then reads the transcript
for the things you asked for: a calendar event, an email draft, a reminder. Tapping
a suggestion opens the right app, prefilled. Nothing is sent to a server: speech
recognition, speaker labelling and the language model all run on the phone.

## The two halves

| | Where it lives | What it is |
|---|---|---|
| **Device firmware** | [`firmware/note-buddy/`](firmware/note-buddy/) in this repository | ESP32-S3 firmware: records to the SD card, serves the audio over a local web server, OTA updates |
| **Phone app** | `app/android/` | Kotlin/Compose. BLE + HTTP sync, on-device speech recognition and speaker labelling, on-device LLM for action suggestions |

Both halves are tracked in this repository, so one clone contains the complete source.
Firmware is an ordinary directory, not a submodule or separate checkout.
Its previous Git history is preserved by the import merge; the [old repository](https://github.com/zeeshanhaque21/note-buddy) remains available for historical releases and issues.
Firmware CI and release workflows live in the root `.github/workflows/` directory.

## What to buy

**Device:** [Waveshare ESP32-S3-ePaper-1.54 (V2)](https://www.amazon.com/dp/B0GV417JB7?ref=ppx_yo2ov_dt_b_fed_asin_title&th=1),
the no-touch variant with the lithium battery fitted (Waveshare SKU 32298, English
variant 32299). It is a 1.54" 200x200 e-paper screen with two buttons, an ESP32-S3,
8 MB flash, 8 MB PSRAM, and an ES8311 codec with an ES7210 mic. Pin-by-pin detail
and the rest of the board is in [`docs/HARDWARE.md`](docs/HARDWARE.md).

**Battery:** [this 1S LiPo](https://www.amazon.com/dp/B0GR14VMW5?ref=ppx_yo2ov_dt_b_fed_asin_title&th=1)
sits in the pendant's back bay. That bay is modelled around a **25 x 42 x 10 mm
pouch cell with an MX1.25 2-pin JST plug**, which is what the board's battery
header takes. Check the linked cell's dimensions before printing the case; if it
is thicker than 10 mm the bay parameter in
[`hardware/enclosure/enclosure.fs`](hardware/enclosure/enclosure.fs) (`batteryT`)
needs to change.

**Case:** [`hardware/enclosure/`](hardware/enclosure/) holds the Onshape
FeatureScript, the STEP and STL exports, and 3MF files ready to print. The board
is not included in the print files.

## How the pieces fit together

```
ESP32-S3 pendant                     Android phone
  record button                        app.notebuddy
  ESP32-S3-ePaper-1.54                   |
  SD card (/notes/*.wav)                 |-- BLE: discover, bond, command
        |                                |-- HTTP: pull the WAV off the device
        +--- captive portal (Wi-Fi) ---->|
                                         |-- sherpa-onnx Parakeet: transcript
                                         |-- Nemotron-3: who spoke when
                                         |-- LiteRT-LM (Gemma 4 E2B): what you asked for
```

The BLE and HTTP contract is in
[`docs/PHONE_LINK_PROTOCOL.md`](docs/PHONE_LINK_PROTOCOL.md). The device
advertises as `NoteBuddy-XXXX`, serves `_notebuddy._tcp` over mDNS, and keeps its
settings in the `notebuddy` NVS namespace.

## Running it yourself

**Firmware** (needs `arduino-cli` and the ESP32 core):

```sh
cd firmware/note-buddy
arduino-cli compile \
  -b "esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M" \
  ./note_buddy
arduino-cli compile --upload -p /dev/cu.usbmodemXXXX \
  -b "esp32:esp32:esp32s3:PSRAM=opi,PartitionScheme=custom,CDCOnBoot=cdc,FlashSize=8M" \
  ./note_buddy
```

After the first flash the device can update itself over the air from the portal's
`/ota` page. It needs an SD card, and on a fresh device you set Wi-Fi from the
captive portal on first boot.

**App** (needs JDK 17 and the Android SDK, `compileSdk 37`, `minSdk 31`):

```sh
cd app/android
./gradlew :app:assembleLiveDebug
adb install -r app/build/outputs/apk/live/debug/app-live-debug.apk
```

Speech recognition models are not in the repo. The app downloads them on first
run, or you can sideload them into `files/models/`.

## Benchmarks

`bench/` holds the measurement harnesses and their results, because most of what
was decided here was decided by a number:

- [`bench/llm/RESULTS.md`](bench/llm/RESULTS.md) and
  [`bench/llm/desktop/RESULTS.md`](bench/llm/desktop/RESULTS.md) — on-device and
  Mac comparison of MiniCPM5-2B against Gemma 4 E2B/E4B for turning a transcript
  into phone actions. Gemma 4 E2B is the default.
- [`bench/actions/`](bench/actions/) — the frozen evaluation set of 32 real
  transcripts and what each model gets right.
- [`bench/diarization/`](bench/diarization/), `bench/audio_synth/` — speaker
  labelling and the synthetic multi-voice conversations the tests are built from.

## Licences

The firmware is MIT (`firmware/note-buddy/LICENSE`). It descends from
[Pala Note](https://ko-fi.com/s/674a1a82e0) and the Nekogotchi pet module from
[pala-nekogotchi](https://github.com/defcon1702/pala-nekogotchi); both are
credited in the firmware README.
