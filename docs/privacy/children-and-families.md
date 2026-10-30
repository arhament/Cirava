# Children and families — review (Phase 21)

**Decision needed from the owner.** This is a review, not legal advice.

## What is true today

- Cirava is a family app: circles, location sharing, check-ins, a planner. Families include children.
- There is **no age gate**: anyone with an email address can create an account. No date of birth is
  asked or stored.
- Nothing in the product treats a child's account differently: a child can share location, be
  shared with, message, call, and (when configured) use the assistant.
- Location sharing is consent-gated per viewer (ADR 0012/0038). A parent cannot see a child's location
  unless the child's account granted it — which protects the child's consent, and also means "a
  parent sets up a child's phone" is the child's account granting, on the child's phone.

## What follows

1. **Do not list Cirava as designed for children** (Play "Families" / Designed for Families, the
   App Store Kids category) until (2)–(4) exist. Under Google Play's Families policy an app whose target
   audience includes children must meet its requirements — no third-party SDKs that are not
   self-certified for families, and specific rules on ads and data; and laws such as COPPA (US, under
   13) and GDPR Article 8 (EU, under 13–16 by member state) require verifiable parental consent before
   collecting a child's data.
2. **An age question at sign-up**, stored only as "over the threshold or not", refusing accounts under
   the threshold until a parental-consent flow exists.
3. **A parental-consent flow** if children are to be first-class: a verified adult in the same circle
   consents on the child's behalf, recorded as a consent row like a location grant.
4. **Defaults for a minor's account**: no assistant, no calls from people outside their circles, no
   location history, shorter retention.

## Recommendation

Set the minimum age to 13 (16 for the EU/UK) in the privacy policy and the store listing now, add the
age question before release, and treat a children's mode as its own later phase. Until the owner
decides, the store listing must not claim suitability for children.
