# Independent context critic

Verdict: FAIL.
Reviewer: fresh-context native Sonnet session `ses_f00243451ffeSyIURvtL5SyWq4`.
The reviewer inspected source only and did not run builds, tests or device commands.
Its editing tool denied writing this report; the lead preserved the reported findings here.
All defects below require reproduction rather than being treated as measured device findings.

## Improvements recognized

Phone recording start and BLE handshake use a cached snapshot rather than awaiting a fix.
BLE and Wi-Fi context exchanges precede transfer.
`rctx_seg_ms` precedence is order-independent.
Context persists before ACK.
Legacy context remains absent rather than zero.
`applyNearbyAddress` preserves current edits and does not resurrect deleted notes.

## Reported high-priority defects

- `ProcessingQueueImpl.kt:107,129,164,196-201,237,307`: stale whole-note upserts can erase an address applied after the queue snapshot.
- `RecordingContextProvider.kt:149-172`: `removeUpdates` is registered only for cancellation, not successful callback completion, despite a zero-interval listener.
- `NativeReverseGeocoder.kt:42-69` and `NoteBuddyCore.kt:167-174`: failed lookups have no later retry or startup backfill.
- `RecordingContextProvider.kt:127`: `approximate = !hasAccuracy()` can misclassify a coarse-only grant as precise.
- `NoteStore.kt:118-123`: rounding invents accuracy when none was measured and indiscriminately marks quantized BLE locations approximate.
- `NativeReverseGeocoder.kt:42`: the approximate argument does not restrict address precision.
- `RecordingContextProvider.kt:121`: a missing fix timestamp becomes now.
- `RecordingContextProvider.kt:100-101`: an older platform last-known fix can replace the newer cache.

## Reported medium-priority defects

- `NoteDetailScreen.kt:634,662,665`: freshness uses viewing time rather than age at recording start.
- `context_store.cpp:89,115-135`: time-only updates retain revoked coordinates, and new coordinates can inherit old accuracy/fix timestamps.
- Context messages and the domain context lack a metadata version.
- `RecordingContextProvider.kt:70`: synchronization is hard-coded true without evidence; firmware adoption does not consult the claim.
- Tests named for capture/handshake latency call helpers rather than actual orchestration boundaries.
- Address-edit tests are sequential and omit stale queue snapshots.
- Deduplication tests exercise serialization rather than `appendNoteMetaBlock`.
- NVS update/load/save, runtime clock-trust decisions and interrupted metadata persistence lack direct proof.
- Compact BLE budget tests omit the enclosing `op` and `id`; the reviewer estimates roughly 25 extra bytes, not a measured transport failure.
- Firmware compact serializers are not the actual Android wire sender.

## Additional reported risks

- `PhoneRecorder.kt:187-189`: cancellation is swallowed.
- `RecordingContextProvider.kt:96`: denied permission can still return cached coordinates.
- Legacy `rctx_seg_unix` has no range check.
- Background address-merge IO exceptions can escape the launch.
- `NotesRepositoryImpl.kt:529-533`: reads occur outside the mutation mutex.
- Context lacks refresh during long connections.
- Firmware metadata truncation-before-write is not proven power-cut safe.
- While streaming, `phone_link.cpp:610-619` rejects commands other than set_mode as busy, potentially preventing context refresh.

## Required falsifiers

Take a stale note snapshot, apply an address, then upsert a status copy and assert the address survives.
Exercise a real queue with geocode completion mid-STT and check its final Ready note.
Assert location listener removal on success, timeout and cancellation.
Make geocoding fail then succeed on a backfill pass without recreating a deleted note.
Roundtrip coarse-only and unknown-accuracy fixes without claiming fine precision.
Block both fix acquisition methods while exercising actual recording-start and BLE-handshake paths.
Measure the full BLE JSON envelope against its transport limit.
Host-test time-only updates, explicit location revocation and replacement fixes with absent accuracy/time.

## Physical gates still unverified

BLE MTU and old-firmware compatibility, clock over deep sleep/reboot/power loss, actual offline geocoding, permission denial/coarse/revoke, pre-roll timestamps, power-cut metadata persistence, uncertainty UI and recording-under-transfer remain unverified.
