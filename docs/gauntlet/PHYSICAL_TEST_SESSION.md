# Physical test session

## Authorization and safety

The user confirmed both the ESP32 and Pixel were available for testing, unlocked the phone and allowed interrupting the long note if necessary.
The phone initially had 7% battery and no power connection, then was connected to power and reached 14% during testing.
The ESP32 was connected by USB on `/dev/cu.usbmodem2101`.
Passive serial read confirmed the expected MAC `ac:27:6e:d1:ee:c8`, bonded state and BLE startup.
No new firmware or APK was installed during this session.
No recordings were deleted, no source excerpts were published and the long transcription was not interrupted.
Screenshots remain local under gitignored `build/deployment-validation`.

## Observed physical results

The installed phone UI initially showed last-confirmed Standby.
Selecting Always on caused a real device acknowledgement, not merely an optimistic UI state.
The UI then displayed last-confirmed Always on and serial contained `ok:true,mode:always_on`.

A synthetic phrase was spoken by the Mac's native speech synthesizer at 140 words per minute:

> Note Buddy validation. This is a short recording test. The purple notebook has seven pages. End of recording test.

The device opened and finalized `note_053`, reporting 208128 audio bytes.
Returning to Standby received `ok:true,mode:standby`.
The always-on session reported `75s 1 notes 0 drops err=0`.
This proves physical mode command acknowledgement and firmware-reported capture/finalization without reported drops/errors.
It does not yet prove playable WAV bytes, phrase recognition, clock accuracy or transcription quality.
The captured waveform has not been independently downloaded or listened to yet.

## Transfer behavior and current obstacle

Phone Sync connected to the device and reported three notes waiting.
The app showed Receiving notes while the existing long note still showed Transcribing.
The transfer began with older pending note `0-51`, not the short sample `0-53`.
Its retained `audio.wav.part` grew from 85824512 to 85854208 bytes in a five-second observation, then reached 108583936 bytes in a later read.
This is measured transfer progress during existing processing, not proof of a finalized receipt or ACK.
The phone still had 53 durable notes: 52 Ready and one Transcribing at the inspected point.
The sample's note JSON and complete WAV were not yet present on the phone.
No partial download was discarded to bypass the older recording.
Serial also reported one ended sync window with `failures=1`; subsequent transfer progress does not erase that failure observation.

## Gates not passed

The sample's final WAV integrity, actual phrase transcript, full receipt/ACK, successful remote enrichment and sharing/playback remain pending.
Capture during an actual transfer has not been exercised in this session.
The board reported USB power present and sleep suppressed, so this session cannot prove battery-only standby/deep sleep or its power consumption.
No device-context uncertainty, GPS permission, voice enrollment consent or speaker-calibration gate is marked passed.
Independent critics still reject the current context and enrichment repair candidates; those candidates were not deployed.

## Subsequent receipt and waveform validation

The older transfers completed: `0-51` finalized at 140562476 bytes and `0-52` at 61177900 bytes.
The short sample `0-53` then arrived at 208172 bytes with persisted note metadata and recording context.
All three IDs are in the phone's actual received ledger `files/received/ac_27_6e_d1_ee_c8.txt`.
This supersedes the earlier observation that the short sample had not yet arrived.
The sample is Queued, with no transcript yet.

Independent full-file WAV decoding found mono 16 kHz, 16-bit PCM, 104064 frames and a duration of 6.504 seconds.
Its data length exactly matches the declared frames and RIFF file size.
Peak amplitude is 31323, RMS amplitude is 1942.05 and 104013 samples are nonzero.
This proves a structurally valid non-silent recording, not that the complete synthetic phrase was intelligible or captured without clipping.
Full-file SHA256 is `ec1a85e5ef5fc47f04f0cf66fbc4a63f7e6ad7dfae6d9dda1185889e49c8b78a`.
The earlier "WAV integrity pending" state is therefore superseded for structural integrity and file decoding only.
Actual source-device checksum equality, subjective playback, source phrase recognition and server-side ACK state remain unverified.

Persisted context carries a recording start, an earlier sync time, offset -420 minutes, approximate coordinates and 100 m accuracy.
The stored `timeSynchronized` field is false; this is not evidence of a trusted-clock acceptance pass.
No raw coordinates or recorded speech are published in this report.

## Production-class recognition proof

The user authorized disregarding the long transcription for testing.
Immediately before stopping its app process, the lead verified the original long-note audio at 118729644 bytes, the sample audio at 208172 bytes and no active partial transfers.
The long transcription had no persisted transcript and still reported Transcribing; its in-memory processing was interrupted knowingly, not claimed to be resumable.
No audio or metadata was deleted or rewritten.
The sample was copied to a uniquely named debug probe input, with the same full-file SHA256 verified.

The existing, already-deployed `PipelineProbeService` was resolved through Android's service query and used without installing a new APK.
It runs the production `ChunkedTranscriber`, `Diarizer` and alignment classes on that WAV, without approving a review or mutating the note queue.
The command selected the same `gpu_fp32` configuration already used by the live app.
The bounded wait checked both output and fatal/probe error signals.

The actual output reports 104064 samples, 6.504 seconds, 18 timed words, one speaker and one diarization run.
The accelerator was GPU, `diar_config` was `gpu_fp32`, and no GPU fallback was reported.
Single-run timings were STT decode 1595 ms, diarization 1263 ms and total 11606 ms, including model loading.
These are smoke-test observations, not a benchmark or accuracy calibration.
The phone's measured post-stop idle battery temperatures were 36.0 C in three readings and Android reported light thermal throttling; no sustained or batch benchmark was run.

Comparing the actual transcript tokens with the scripted phrase found two differences: "Note" was recognized as "No", and "the" before "purple notebook" was absent.
The end-of-recording marker was recognized.
This is direct capture-to-production-recognition proof on one synthetic sample, not perfect fidelity or generalized speaker/ASR accuracy.
The waveform has not been subjectively listened to, so the differences are not attributed exclusively to ASR rather than the capture path.

The probe does not run correction/description enrichment, update the sample note's status to Ready or certify review/sharing behavior.
The original sample note remains Queued in the persisted app repository.
Recognition outputs remain private on the phone; only nonprivate test statistics and synthetic-reference differences are recorded here.
