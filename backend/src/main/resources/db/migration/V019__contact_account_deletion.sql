-- What happens to somebody's emergency contact when the contact deletes their own Cirava account
-- (recovery audit R13, 2026-10-28).
--
-- V017 declared `emergency_contacts.account_id ... ON DELETE SET NULL`, intending the owner's note to
-- degrade to the name and number they wrote. Two of V017's own CHECKs make that impossible in the
-- cases that matter:
--
--   * a contact listed *only* by account (no phone, no email) becomes unreachable, which
--     `CHECK (account_id IS NOT NULL OR phone IS NOT NULL OR email IS NOT NULL)` forbids;
--   * a Pending/Verified/Declined contact keeps its verification with no account, which
--     `CHECK (verification = 'Unverified' OR account_id IS NOT NULL)` forbids.
--
-- Either way Postgres refuses the SET NULL, the whole `DELETE FROM accounts` fails, and a person
-- cannot delete their account because somebody else once listed them. The code meant to handle it,
-- `EmergencyContactStore.unlinkAccount`, had no caller — and would have hit the first CHECK anyway.
--
-- So the rule runs here, before the account row goes, on every path that deletes one:
--
--   * a contact the owner can still reach by what they wrote down is unlinked and returns to
--     `Unverified` — nobody can confirm anything for an account that no longer exists;
--   * a contact reachable *only* through the deleted account is removed. Keeping a row that reaches
--     nobody would show the owner a contact who will not be told, which is the one thing a safety
--     list must never do. Its delivery history goes with it (ON DELETE CASCADE in V017).
--
-- The owner is not yet told that this happened; that belongs to the privacy work in Phase 21.
CREATE FUNCTION emergency_contacts_release_account() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    DELETE FROM emergency_contacts
     WHERE account_id = OLD.id AND phone IS NULL AND email IS NULL;
    UPDATE emergency_contacts
       SET account_id = NULL, verification = 'Unverified', verified_at = NULL, updated_at = now()
     WHERE account_id = OLD.id;
    RETURN OLD;
END;
$$;

CREATE TRIGGER accounts_release_emergency_contacts
    BEFORE DELETE ON accounts
    FOR EACH ROW EXECUTE FUNCTION emergency_contacts_release_account();
