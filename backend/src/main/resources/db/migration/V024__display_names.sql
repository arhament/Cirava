-- ---------------------------------------------------------------------------------------------
-- Display names (docs/adr/0053): an optional name a person chooses for themselves, shown to the
-- people who share an active circle with them. Never required, never their email, and gone with
-- the account. Validated by the service (letters and ordinary punctuation, no control or
-- direction-override characters); the CHECK is the last line of defence on length only.
ALTER TABLE accounts ADD COLUMN display_name text CHECK (display_name IS NULL OR char_length(display_name) BETWEEN 1 AND 40);
