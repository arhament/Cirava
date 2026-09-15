# Cirava Development Rules

These rules govern how this repository is worked on, by anyone or anything (including an
AI assistant) making changes. They exist to keep Cirava's foundation trustworthy as it
grows into a location/safety product that people depend on.

1. **The repository is the source of truth.** Never assume prior context, a summary, or
   memory of an earlier conversation reflects the current state of the code. Read the
   actual files before describing or changing them.
2. **Inspect before modifying.** Understand what a file currently does — and why — before
   editing it. Check for existing usages before renaming, deleting, or changing a
   signature.
3. **Small, incremental changes.** Prefer several focused, reviewable changes over one
   large one. A change should be easy to reason about and easy to revert on its own.
4. **No destructive changes without explicit approval.** Deleting files, dropping data,
   rewriting history, or force-pushing requires the user's explicit go-ahead first —
   never inferred from an earlier, unrelated approval.
5. **Test every meaningful change.** A build succeeding is not the same as a feature
   working. Run the relevant unit/instrumented tests, and add coverage for new logic
   that doesn't already have it.
6. **Don't claim completion without verification.** "Should work" is not "verified to
   work." Report what was actually run (build, tests, lint, on-device check) and its
   real output — never assume success.
7. **Don't add unnecessary dependencies.** Every new library must be justified by a real,
   current need — not a hypothetical future one. Prefer what's already in the version
   catalog before reaching for something new.
8. **No secrets in source control.** API keys, tokens, credentials, and signing material
   never get committed, not even temporarily "to fix later."
9. **Privacy and security are first-class requirements**, not something added at the end.
   See the Security & Privacy section of `ARCHITECTURE.md` — new code touching location,
   identity, or another person's data must satisfy those principles from the first
   commit that introduces it, not a later cleanup pass.
