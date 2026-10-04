# Firmware context independent critic, round two

## Verdict and evidence boundary

FAIL from inspection of the actual parse, persistence, freeze, metadata and BLE/HTTP acknowledgement paths.
Preserved from the critic's returned report because report writing was unavailable.
The lead independently executed 67 host merge/typed-parse checks and the existing context suite successfully.
Those host checks do not test Preferences persistence failures.
The critic did not independently execute host tests, production compilation or physical operations.

## Blocking findings

- Preferences initialization, writes and removals are unchecked, so revocation can acknowledge success while old coordinates remain durable.
- Missing checksums permit first-write or interrupted per-field updates to appear readable.
- Checksum mismatch permanently blocks later supported updates without distinguishing recoverable corruption from a protected future version.
- Present unsupported or malformed frozen metadata versions silently become legacy while known fields are retained.
- Explicit null clearLocation/timeSynchronized values bypass strict boolean rejection.
- Timezone strings accept line delimiters that can inject metadata keys such as transferred into the note metadata writer.

## Required persistence proof

Use the actual production persistence seam with injected initialization, write, removal and readback failures.
Verify that failed durable revocation cannot return success to BLE or HTTP callers.
Interrupt first-store and replacement writes, reboot through the read path, attempt freeze, then exercise a valid supported-version recovery update.
Protect unknown-version stores without permanently disabling recovery from known-version corruption.
Reject malformed frozen context blocks rather than restamping them as legacy.

## Lead repair direction

Replace the fragile per-field checksum protocol with a checked atomic record, including verified persistence before success acknowledgement.
Validate timezone tokens before persistence and metadata serialization.
Retain strict presence typing for every optional boolean.
The builder has resumed on this narrow brief.
No firmware was flashed on the strength of the host suite.
