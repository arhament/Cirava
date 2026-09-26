-- Phase 15: gathering reminders (docs/adr/0044).
--
-- The reminder is sent by the **server**, not scheduled on the phone. Three reasons, and the
-- third is the one that decides it:
--
--   * An exact alarm on Android 13+ needs SCHEDULE_EXACT_ALARM, a permission Google restricts to
--     apps whose core function is alarms. Cirava's is not, and asking for it to say "dinner is in
--     an hour" would be the kind of over-reach this product refuses.
--   * An inexact alarm or a WorkManager job would be a second scheduling mechanism in an app that
--     deliberately has none (ADR 0024 evaluates safety deadlines on reads, not alarms).
--   * A phone that is off, flat or out of signal when the reminder is due would simply miss it.
--     The server does not, and the wake-up it already sends (Phase 11e) arrives when the phone
--     comes back.
--
-- `reminder_sent_at` is the sent marker, so a sweep that runs twice - or two instances sweeping at
-- once - cannot remind anybody twice. The UPDATE that claims a row is the lock.
ALTER TABLE gatherings ADD COLUMN reminder_sent_at timestamptz;

-- The sweep's read: gatherings starting soon that nobody has been reminded about. Partial, so the
-- index stays small as history accumulates - the overwhelming majority of rows have been reminded
-- or are in the past, and neither is ever scanned.
CREATE INDEX gatherings_due_reminder_idx ON gatherings (starts_at)
    WHERE reminder_sent_at IS NULL AND lifecycle = 'Scheduled' AND recur_freq IS NULL;
