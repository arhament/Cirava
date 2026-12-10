# ADR 0055 — Google Gemini as a second assistant provider

**Status:** Accepted 2026-12-10 (owner's request: the project must use the Gemini API). Extends
ADR 0049 decision 9; every other decision of ADR 0049 is unchanged.

## Context

ADR 0049 put the assistant's language model behind `AssistantModel`, with Anthropic as the only
implementation. The owner's project now requires Google's Gemini API. Everything that keeps the
assistant safe lives outside the model: tools run as the person asking and are authorized by
the existing services, cards carry the facts, writes are proposals the person confirms, the
audit stores no content, and the server keeps no conversation. Changing the provider changes
none of that. Only the adapter that translates one model turn each way is new.

## Decision

1. **`CIRAVA_ASSISTANT_PROVIDER=gemini`** selects `GeminiAssistantModel`. Its key is read from
   `GEMINI_API_KEY` only, so a key left over from the other provider is never sent. Configuration
   refuses `gemini` without that key, and refuses a model id that is not a plain id, because the
   id is part of the request path.
2. **REST `generateContent` on the backend's own Ktor client, not Google's SDK.** The backend
   already makes outbound calls to Google (FCM, Routes, Play) this way. Without an SDK, the request
   and response shapes are plain JSON that the adapter owns and its tests check, and nothing is
   added to the dependency graph that `infra/local/osv-scan.mjs` must watch.
3. **The key goes in the `x-goog-api-key` header, never in the URL**, so it cannot reach an access
   log or an exception message. Provider failures are reported by HTTP status and Google's error
   status (for example `RESOURCE_EXHAUSTED`). Google's error message text is never logged.
4. **Default model `gemini-3.5-flash-lite`** (`CIRAVA_ASSISTANT_MODEL` overrides). On 2026-12-10,
   Google's models page marked it Stable, recommended it for new projects, and listed it as free
   of charge on the free tier, with no shutdown date announced. `gemini-2.5-flash` was rejected
   because it shuts down on 2026-12-01.
5. **Translation rules.**
   - Tool schemas are converted to Gemini's OpenAPI subset: `additionalProperties` is dropped,
     and `["string","null"]` becomes `type: string, nullable: true`. A tool with no inputs is
     declared without `parameters`, because Gemini rejects an object schema with no properties.
     Gemini has no strict mode, so the tools still validate every input themselves, as they
     already do.
   - The model's tool-calling turn is replayed exactly as received. This keeps any
     `thoughtSignature` on its parts, which Gemini's thinking models require back.
   - Function calls without an `id` get one local to the question (`call_<round>_<index>`).
     When Gemini supplies an `id`, the matching `functionResponse` echoes it. Results go under
     `output` and refusals under `error`, which is Gemini's convention.
   - Finish reasons: `MAX_TOKENS` is reported as truncated. `SAFETY`, `RECITATION`,
     `PROHIBITED_CONTENT`, `BLOCKLIST`, `SPII` and `LANGUAGE`, or a blocked prompt, are reported
     as a refusal. `MALFORMED_FUNCTION_CALL` and any unknown reason are a provider failure. None
     of these is shown as an answer.
6. **Timeouts and retries.** Requests have a 60-second timeout on the shared outbound client
   (its default is 10 s, which is too short for a thinking model). HTTP 429, 500, 503 and 504,
   and network errors, are retried twice with a growing delay. Any other status fails at once.

## Alternatives considered

- **Google Gen AI Java SDK (`com.google.genai:google-genai`).** Rejected for now: it brings a
  second HTTP stack and its own Jackson version into a graph that is already pinned for advisories
  (see `backend/build.gradle.kts`), and its tool-loop helpers would have to be bypassed anyway,
  because Cirava's loop must authorize and audit every call.
- **Calling Gemini from the app.** Rejected for the reason ADR 0049 gives: the key would be in the
  APK.
- **Replacing Anthropic.** Not needed. The two adapters sit behind the same interface, and
  configuration chooses one per deployment.

## Consequences

- **Data processing.** The person's question, the reduced tool results (ADR 0049 decision 3) and
  the labels they chose to send are processed by Google. On the free tier, Google states that
  content is used to improve its products. A deployment with real users should use a paid
  (billing-enabled) key, and the privacy policy must name Google as a processor when this provider
  is on.
- **Verification.** `GeminiAssistantModelTest` checks the adapter against a local stand-in for the
  API: the request it builds, the replay of the model turn, the ids, every finish reason, errors
  and retries. A real call has not been verified, because no key was available when this was
  written. The first real question after a key is set is that check.
- **Effort.** The Anthropic adapter sets low effort. Gemini's thinking settings differ by model
  family, so none is sent and the model's default dynamic thinking applies. A per-model
  `thinkingConfig` can be added once real latency is measured.
- **Model ids change.** Gemini model ids are retired on a schedule
  (ai.google.dev/gemini-api/docs/deprecations). The default needs reviewing whenever Google
  announces a shutdown, and `CIRAVA_ASSISTANT_MODEL` can be changed without a release.
