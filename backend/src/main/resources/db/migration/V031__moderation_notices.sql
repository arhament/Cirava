-- ---------------------------------------------------------------------------------------------
-- Moderation notices and private notes (owner decisions R-3 and R-4, 29 Nov 2026). Additive only.
--   private_note: the moderator's own words, never emailed or exported.
--   notice: whether the person was told by email: Sent, Failed, Skipped (a documented exception, or not applicable).
--   notice_skip_reason: why a notice was not sent when it would have been (required for an exception).
ALTER TABLE moderation_actions
    ADD COLUMN private_note       text CHECK (private_note IS NULL OR char_length(private_note) BETWEEN 1 AND 2000),
    ADD COLUMN notice             text CHECK (notice IS NULL OR notice IN ('Sent', 'Failed', 'Skipped')),
    ADD COLUMN notice_skip_reason text CHECK (notice_skip_reason IS NULL OR char_length(notice_skip_reason) BETWEEN 1 AND 500);
