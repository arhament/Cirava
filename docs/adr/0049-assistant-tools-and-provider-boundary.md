# ADR 0049 — The assistant: authorized tools, cards, confirmation, and the provider boundary

**Status:** Accepted (Phase 19). The provider is implemented and **off** in every deployment
until the owner configures and approves it (cost and data processing are theirs to accept).
**Date:** 2026-10-29
**Extended by:** ADR 0055 (2026-12-10). Google Gemini is a second provider (`CIRAVA_ASSISTANT_PROVIDER=gemini`) behind the same boundary.

## Context

Phase 19 asks for an assistant that answers questions about a person's circle — where
people are, when somebody arrives, whether anybody needs help, what is planned — and that
never invents any of it. The roadmap's shape is: intent → permission-aware tools → Cirava
services → authorization → truthful answer; the model never sees data the requester could
not see; every answer cites freshness.

Two facts about Cirava decide most of the design:

- Every read the assistant would need already exists as a service method that takes the
  requesting account as `actor` and authorizes inside itself (`LocationService.circleSnapshot`,
  `TripService.circleTrips`, `SafetyService.circleSafety`, `PlannerService.calendar/tasks`,
  `CircleService.viewOf`). A tool that calls those *as the person asking* inherits every rule
  — grants, membership state, roles — with no second copy of the rules to drift.
- A language model writes free text. Nothing in a prompt can make free text incapable of a
  wrong number. So the facts a person relies on must not *come from* the text.

## Decision

1. **Server-side, per request, as the person.** `POST /v1/assistant/ask` runs a bounded tool
   loop in the backend. Every tool call executes the existing service method with the
   authenticated account as `actor`, scoped to the one circle the request names; the service
   authorizes it. A denial is returned to the model as a denial with its reason, never as
   empty data that reads like "nobody".
2. **Cards carry the facts; the text only points at them.** Each tool result produces
   *cards* — the authoritative record (a member's location with its capture time and
   freshness, a trip with its ETA and when it was computed, a check-in, an alert, an
   event, a task) — returned to the phone beside the model's text. The app renders the
   cards from the service's own values, with "as of" times, whatever the text says. The
   model receives a reduced view of the same result (below) and a card reference.
3. **What the model may see.** Tool results sent to the provider contain identifiers local to
   the request (`m1`, `m2`, `c3`), the labels the person chose to send for this question,
   states, times, ages and freshness classes. **Never** coordinates, accuracy circles,
   addresses, phone numbers, email addresses, message bodies, emergency-contact details or
   location history. "Where is X" is answered as "last updated 4 minutes ago (Recent)" plus
   the card, which the app shows on the map. Names: accounts have no names on the server
   (recovery finding R11). The phone may send the person's own private labels for the
   circle's members with a question; they are used for that request and stored nowhere.
   Text that members wrote and the asker can already see — event and task titles, trip
   destination labels, journey labels — does reach the model when a tool returns it. It is
   other people's writing, so the system prompt treats every tool result as data and never as
   instructions; the worst an injected instruction can achieve is a proposal the person must
   still confirm themselves (decision 5).
4. **No tool for anything private to a conversation or a contact.** There is no messaging
   tool, no emergency-contact tool and no history tool. The set is: circle members, member
   locations (latest point only), shared trips, safety state, upcoming events, open tasks.
5. **Writes are proposals.** The only write is "add a task", and the model can only
   *propose* it. The proposal is held for 10 minutes, bound to the account, and executed
   only when that account confirms it, through `PlannerService.createTask` as them (which
   authorizes again). The model can never start, end, raise, acknowledge or resolve
   anything in safety, grant or revoke location, send a message, or invite anyone. This is
   ADR 0048's rule for automations applied to the assistant.
6. **Bounded.** At most 6 tool rounds per question; at most 12 prior turns of 2 000
   characters each; 20 questions per account per hour (Redis-backed, fail closed). The
   history is sent by the phone each time: the server stores no conversation, and each
   question re-reads current state instead of trusting an earlier answer.
7. **Honest about what it did.** The response says whether any tool was used (`grounded`).
   An answer with no tool call is shown as "not checked against your circle". A refusal or a
   provider failure is shown as such; no fallback text is synthesized. If no provider is
   configured the route answers `503 assistant_unavailable` and the app says the assistant
   is not set up on this server — it does not pretend.
8. **Audit without content.** Each tool call writes `assistant_tool_calls`: account, circle,
   tool, outcome (`ok`/`denied`/`invalid`/`failed`), time. No inputs, outputs, prompts or
   answers. Rows older than 30 days are removed by upkeep. Application logs carry the same
   and nothing more.
9. **Provider: Anthropic Claude through the official Java SDK** (`com.anthropic:anthropic-java`),
   behind an `AssistantModel` interface the tests replace with a scripted model. Model
   `claude-opus-5-5` by default (`CIRAVA_ASSISTANT_MODEL` overrides), effort `low` (short
   conversational answers), strict tool schemas, `tool_choice` auto. The provider is used only
   when `CIRAVA_ASSISTANT_PROVIDER=anthropic` and `ANTHROPIC_API_KEY` are set in the backend's
   environment; the key never reaches the app. The adapter is tested against a local HTTP
   server speaking the Messages API shape, so the request it builds and the responses it
   parses are verified without spending anything; a real call is not verified until the
   owner supplies a key.

## Alternatives considered

- **Run the model on the phone** — rejected: the key would have to be in the APK, which is
  forbidden, and an on-device model cannot authorize anything the server must decide.
- **Give the model coordinates** — rejected: it needs none to say how old a point is, and a
  coordinate sent to a third party is a disclosure the circle's grants never covered.
- **Let the model write the facts and check them afterwards** — rejected as the primary
  mechanism: a checker misses what it does not parse. Cards make the facts independent of the
  text; the text can still be wrong in its wording, and the UI says it is the assistant's.
- **Store conversations server-side** — rejected: a transcript of questions about a family's
  whereabouts is a dataset nobody asked us to keep.
- **Server-side refusal fallbacks** (`fallbacks: "default"`) — deferred: every request field
  the adapter sends is one that can only be proven against the live API, and no key exists.
  Refusals are handled by stop reason and shown honestly; enabling fallbacks is a one-line
  change to make once a real call can confirm it.

## Consequences

- Owner decisions before it can run anywhere: an Anthropic API account and key (paid per
  token), acceptance that the reduced tool results and the person's question text are
  processed by Anthropic under its data policies, and the per-account rate.
- The roadmap lists places among the tools. Saved places are kept on the phone, not the server, so
  there is no places tool: the assistant cannot say "she is at home", only how old a location is, and
  the card puts it on the map where the phone's own places are drawn. A server-side place tool needs
  places on the server first, which is a privacy decision of its own.
- Names stay weak until R11 (server-side display names) is done; labels the person set on
  the phone are the bridge.
- `docs/security/phase-11-review.md` (Phase 19 addendum) and `TESTING.md` record the controls and the suites.
