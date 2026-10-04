# Direct firmware repair

The lead reproduced four failures with tracked host regressions before repair: oversized future-container overwrite and two metadata overflow cases.
Oversized opaque blobs are now protected from writes instead of guessed as damaged known schemas.
The lead changed clock synchronization to use only the incoming update's explicitly trusted time anchor, never a retained merged anchor.
Tracked checks verify that a location-only update cannot establish clock trust and an uncertain phone clock cannot establish device trust.
Unsigned parsing checks overflow before arithmetic, and legacy segment seconds are range-checked before conversion.
The production update path refuses an unopened Preferences namespace explicitly.

After repair, the lead compiled and ran all five host binaries with C++11 and warnings treated as errors.
The blob spike, merge, base context and end-to-end host suites pass.
Persistence passes 49/49 checks.
The stale-clock production adapter is covered by its shared pure anchor decision plus source inspection; silicon clock behavior is not executed.

Unknown-version bytes remain protected even if their version byte may be corrupted.
That conservative policy intentionally requires operator recovery rather than risking destruction of a genuinely newer store.
No automatic future-schema rewrite is authorized.

Production Arduino compilation, combined Android transport and physical NVS power-loss behavior remain open.
No flashing or all-product approval is claimed.
