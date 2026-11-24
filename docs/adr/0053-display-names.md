# ADR 0053 — Display names

- **Status:** Accepted (2026-10-30); decision 2 widened by two cases (2026-11-24)
- **Context:** Cirava had no shared names: an account was an id, and a person's name was only the
  private label another person typed on their own phone (messaging, ADR 0045). Screens without a
  label showed a 36-character id (the Your location screen, circle member lists). Since the redesign
  the map and messages showed "Member 32c08f" instead — better, but still not a person.

## Decisions

1. **An optional display name, chosen by the person themselves**, on the account row
   (`accounts.display_name`, V024). Never required, never derived from the email, never an email.
2. **Visible only to the people who can already see you:** yourself, and people who are *right now*
   active members of an active circle with you. An invitee who has not accepted, a former
   circle-mate, or a stranger sees nothing (`ProfileService.visibleNames`, `GET /v1/people`).
   Since 2026-11-24 two more people see it, because each is asked to decide something about a person
   and was shown a code: **an owner or admin of a circle the person has asked to join by link**, while
   they wait to be confirmed; and **somebody the person has asked to be their emergency contact**,
   from the asking until they decline or are removed. Both follow from the person's own act. A plain
   member sees no joiner's name; being written down as a contact without being asked tells nobody
   anything; neither case shows the person any name in return.
3. **Safe to render.** One rule on phone and server (`DisplayNames.normalize`): NFC, trimmed, spaces
   joined, at most 40 characters, at least one letter or digit, and no control, format or
   direction-override characters (which can make one name render as another). Names in any script
   are welcome.
4. **Private labels still win.** What you call someone on your phone overrides the name they chose,
   for you only. Order everywhere: your label → their display name → "Member" and a short id.
5. **The assistant** labels people with the asker's label, else the display name the asker may see,
   under an opaque reference ("m1"). It never receives an id it could repeat.
6. **Data rights:** exported in the `account` section; deleted with the account; listed in the data
   inventory. No new table.

## Verified

`ProfileFlowTest` (6): setting and clearing, every refusal, visibility for circle-mates, invitees,
strangers and after leaving, no email in the response, export, deletion. App: names shown on the map,
messages, circle members, the location screen and calls through `PersonNames`.
