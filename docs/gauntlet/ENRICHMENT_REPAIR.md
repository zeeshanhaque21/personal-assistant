# Remote transcript-enrichment repair

SOURCE ONLY: the code in this worktree has not been compiled or run in this session because no shell is available. See "Build and commit status" at the end. Every claim below is a source-level claim, not a test result.

## Scope

This repairs the remote enrichment seam only: `RemoteLlmBackend`, the bounded remote HTTP client in `Http`, and the failure diagnostics and retry policy in `TranscriptEnricher`.
The selected backend, model, endpoint, transcripts and privacy rules are unchanged.
The Pixel currently selects `REMOTE https://moonscapenas.time-mora.ts.net/v1` with model `wbuddy/deepseek-v4.1-flash`.

## Reproduced production seam

The native-complete streaming APK `a22ccef` still fails correction and description on real notes and shows a warning.
A harmless Mac probe established the endpoint's wire behavior: a non-stream request returns HTTP 400 code 11101 ("non-stream requests are unsupported") and the stream request returns HTTP 200 with SSE deltas, `finish_reason: stop` and `[DONE]`.
That probe is not enrichment proof: it did not run the app's prompts or contracts.
The parser tests are not enrichment proof either: they only exercised `decodeReply` on hand-written strings, which is why a full-flow fixture test was added.

## Security defect the fresh critic found

The previous revision surfaced the provider's own `error.message` and `error.code` verbatim, and echoed an unknown `finish_reason`.
All three are provider-controlled: a provider or an intermediary can echo the submitted transcript and the Authorization bearer token back inside them, and that text would be persisted in the note's user-visible warning.
This revision removes every one of those paths: the failure vocabulary is now entirely local.

## Defects addressed

`TranscriptEnricher` caught every exception and wrote a generic warning, so the real cause was hidden from the note's error text and from the logs.
`RemoteLlmBackend` had four fail-open or fail-hard shapes on the real provider payload:

1. A tool-call delta without an `index` threw `JSONException` instead of continuing the open call.
2. A provider that repeats the whole function name in each fragment produced a doubled tool name.
3. HTTP 200 with an `{"error":...}` body (and no `choices`) was treated as a JSON reply and threw a bare `JSONException`.
4. `finish_reason: content_filter` and any unknown finish reason were not distinguished from a normal stop on the non-stream path.

A partial stream that carried content and then an `error` object could append content before throwing; it now fails closed before anything is returned.
A malformed SSE chunk threw a message that could echo chunk bytes; it now reports a fixed protocol reason.
`Http.streaming` is shared by model downloads and has `readTimeout = 0` and `callTimeout = 0`, so a stalled enrichment request could hang a note forever.

## Repair

### Bounded client

`Http.remoteLlm` is a new client derived from `Http.client` with a bounded read timeout (120 s) and call timeout (300 s).
`Http.streaming` and `Http.client` are unchanged, so model downloads keep their unbounded read timeout.
`RemoteLlmBackend` takes an optional `client` (default `Http.remoteLlm`) so a short-timeout client can be injected by tests without waiting the production deadline.

### Fail-closed, fully local diagnostics

All remote failures surface as `RemoteLlmException` (an `IllegalStateException`), whose message is built from a fixed local vocabulary only:

- an HTTP status, for example `Remote LLM HTTP 400 code 11101`;
- at most one provider error code, and only when it matches the allowlist `[A-Za-z0-9_.-]{1,40}`; a code that does not match is dropped entirely;
- a fixed protocol reason for a refusal, truncation, incomplete stream, ambiguous reassembly or unreadable reply.

The provider's free-text `error.message` is never used at all, on any path.
The raw body, the submitted prompt and the bearer token are never echoed.
An unknown `finish_reason` maps to a fixed local reason (`Remote LLM stopped before finishing`) and the raw value is never echoed.
`RemoteLlmBackend.describeFailure` reduces any other throwable to its class name plus fixed hints, so an arbitrary `Throwable.message` cannot leak the prompt or body.

### Body size bound

The response body is read through the okio source with `request(1 MiB)`, so a hostile or broken endpoint cannot exhaust memory.
The bound is deliberately not `InputStream.readNBytes`, which is API 33 only while this module's `minSdk` is 31.

### Provider code allowlist

An error `code`/`type` is surfaced only when it full-matches `[A-Za-z0-9_.-]{1,40}`; anything else is dropped and the failure is reported with the HTTP status alone.
The provider's free-text `error.message` is never read, on any path.
The allowlist lives in the single `RemoteLlmBackend` companion object and is applied by the outer-class `providerCode`/`providerCodeOf` helpers that the call sites resolve.

### Tool-call reassembly

A missing `index` continues the single open call; with two or more calls open it fails closed (`Remote LLM tool call reassembled ambiguously`) rather than splicing two calls' JSON into one argument string.
Fragments key on the provider's `id` when present.
Tool-name fragments accumulate (`"run_"` + `"intent"` becomes `"run_intent"`), a repeated whole name is not doubled, and the genuinely ambiguous `"fo"` + `"o"` case fails closed (`Remote LLM tool name reassembled ambiguously`) instead of trusting a boundary heuristic that silently corrupts the name.

### Deterministic versus transient retries

`RemoteLlmException` carries `retryable`: false for every 4xx, refusal, malformed reply and ambiguous reassembly; true only for a 5xx or a truncated stream.
`TranscriptEnricher.json` retries once only when the failure is `retryable`, so a deterministic 400/401/`content_filter` stops after the first attempt instead of doubling the latency and burning the shared note/work budget. Transient retries stay bounded to one per stage.

### Cancellation

`CancellationException` is rethrown from every catch in `TranscriptEnricher`, including the `json` retry loop, so cancellation aborts instead of being retried and reported as a warning.
`RemoteLlmBackend.executeCall` translates a genuine OkHttp cancellation (`Call.isCanceled()`) into `CancellationException`, so a cancelled in-flight request is treated as caller-goes-away rather than as a correction warning that would mark a note enriched with unchanged text.
A read or call timeout is deliberately NOT translated: it stays an ordinary failure the note reports.

## Tests

`RemoteLlmStreamingTest` adds parser falsifiers: missing tool-call index (single open call), missing index with two open calls fails closed, `id`-keyed fragments interleave, repeated whole function name is not duplicated, fragmented name accumulates (`run_` + `intent`), ambiguous suffix (`fo` + `o`) fails closed, HTTP-200 JSON error, `content_filter` and unknown finish reason fail closed without echoing the raw value, partial content then error, a malformed chunk without echoing it, a provider echo of transcript plus key in both `error.message` and `error.code` is never surfaced, and a 4xx is marked non-retryable.
`RemoteLlmBackendTest` adds wire tests: a 401 surfaces status plus an allowlisted code but not the provider message, a bare string `error` is status-only, HTTP 400 code 11101 is actionable by status and code only, HTTP-200 JSON error is reported, a transcript-plus-key echo in `error.message` is never surfaced, a 4xx is not retryable, and `Http.remoteLlm` has bounded deadlines while `Http.streaming` stays unbounded.
`RemoteLlmEnrichmentIntegrationTest` is new and drives the full `TranscriptEnricher.enrich` correction-plus-description flow through a real `RemoteLlmBackend` against a local HTTP fixture whose handler enforces the wire contract: exact path `/v1/chat/completions`, `stream:true`, no `tools` for enrichment, the expected Bearer `Authorization`, a two-message system+user body and the enrichment system contract; the SSE reply is delivered as two fragmented content deltas, not one whole delta. Cases: the full contract succeeds, a deterministic 400 code 11101 fails closed with an actionable warning, no retry (one request per distinct stage, exactly two total) and preserved transcript, an HTTP-200 JSON error fails closed, a stalled server hits the bounded deadline, a transient 503 is retried once per stage, a real in-flight request cancelled through the production remote call propagates as cancellation, and no key source means no Authorization header.

## Cross-seam follow-ups (not owned here)

These are reported, not edited, because they sit outside this repair's owned files:

1. `ProcessingQueueImpl` line 308 persists `t.message ?: t.javaClass.simpleName` into `enrichmentError`. `RemoteLlmBackend.safeFailureReason(t)` is provided as the drop-in replacement the lead should wire there, so a provider-controlled or prompt-quoting `Throwable.message` can never reach the note. The enricher already returns warnings built from safe reasons, so this only covers the outer catch.
2. `AutoLlmBackend.complete` and `ActionSuggester` use `runCatching`, which swallows `CancellationException`; a cancelled on-device or suggest run could therefore be recorded instead of propagated. This needs the same `CancellationException` rethrow treatment the enricher now has, in the lead's files.

## Proof and limits

A read-only Mac probe of the configured endpoint returned HTTP 400 code 11101 for non-stream and HTTP 200 SSE for stream, but was not the app's request.
The new tests are JVM unit tests against a local fixture; they do not run on the Pixel and are not live-provider success.
Passing these tests would prove the client contract, the diagnostics and the fixture-enforced wire shape, not that the real provider returns valid corrections for the app's actual prompts.
`LlmBackend.complete` is synchronous, so the cancellation test cooperates through OkHttp's own call cancellation, which is the production-usable mechanism available today; a coroutine-aware suspend seam would change the interface and every caller and is reported as a follow-up, not claimed fixed here.

## Remaining

A real Pixel run of the native-complete APK with the new diagnostics is still required: the warning text on a failed note must now name the actual cause, and a successful note must produce corrections, title, tags and summary.
This repair does not claim that outcome.

## Build and commit status

A prior revision failed the lead's focused Gradle compile in 32 s: `RemoteLlmBackend.kt` line 95 unresolved `providerCode`, line 135 unresolved `providerCodeOf`, line 166 unresolved `providerCodeOf`; no tests executed. Cause: the `Failure` companion held those helpers, so unqualified calls from the outer class could not resolve.
This revision moved `providerCode`/`providerCodeOf` out to private outer-class members and put the allowlist regex `PROVIDER_CODE` in the single outer companion, so the previous two-companion-object error is also gone.
This session had no shell, so the fix is a source-level correction that still needs the lead to rerun, from `app/android`, with Java 17 and `ANDROID_HOME` set:
`./gradlew :core:testDebugUnitTest --tests '*RemoteLlmBackendTest' --tests '*RemoteLlmStreamingTest' --tests '*RemoteLlmEnrichmentIntegrationTest' --tests '*TranscriptEnricherTest' --console=plain --max-workers=1`
This is a static-only handoff: the code was reviewed by reading, not compiled.

## Changed paths in the `fix/gauntlet-pixel-enrichment` worktree, `app/android`

- `core/src/main/kotlin/app/notebuddy/core/net/Http.kt` (added `remoteLlm` bounded client)
- `core/src/main/kotlin/app/notebuddy/core/llm/RemoteLlmBackend.kt` (fail-closed decode, fully local diagnostics, retryability, body bound, cancellation seam, injectable client/key)
- `core/src/main/kotlin/app/notebuddy/core/llm/TranscriptEnricher.kt` (safe warnings, warning cap, cancellation rethrow, deterministic-vs-transient retry)
- `core/src/test/kotlin/app/notebuddy/core/llm/RemoteLlmStreamingTest.kt` (parser falsifiers)
- `core/src/test/kotlin/app/notebuddy/core/llm/RemoteLlmBackendTest.kt` (wire tests)
- `core/src/test/kotlin/app/notebuddy/core/llm/RemoteLlmEnrichmentIntegrationTest.kt` (new full-flow fixture test)
- `docs/gauntlet/ENRICHMENT_REPAIR.md` (this file)

## Lead wiring snippet

`ProcessingQueueImpl.suggestNow`, in the outer catch, replace:
```kotlin
enrichmentError = "Transcript enrichment failed: ${t.message ?: t.javaClass.simpleName}"
```
with:
```kotlin
enrichmentError = "Transcript enrichment failed: ${RemoteLlmBackend.safeFailureReason(t)}"
```
