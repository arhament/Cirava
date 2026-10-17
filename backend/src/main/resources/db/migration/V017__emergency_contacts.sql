-- Phase 18 (Safety 2.0): the people to reach when a circle is not enough.
--
-- Cirava's safety model has so far been circle-shaped: a check-in is watched by a circle, an alert
-- goes to a circle's active members. That is the right default and it has one gap -- the people who
-- matter most in an emergency are often not Cirava users at all. A parent, a partner, a neighbour
-- with a key.
--
-- WHAT THIS IS NOT
--
-- It is **not** a route to emergency services. Cirava does not call 999, 112 or 911 and must never
-- imply that it did; a product that leaves somebody believing an ambulance is coming is worse than
-- one that was honest about being a message to their sister. The columns here describe a person the
-- subject nominated and nothing more.
--
-- WHY THE CONTACT IS NOT AN ACCOUNT
--
-- `account_id` is nullable on purpose. A contact who uses Cirava can be reached in the app, and one
-- who does not is reached by whatever the owner wrote down. Requiring an account would exclude
-- exactly the people this exists for.

CREATE TABLE emergency_contacts (
    id              uuid PRIMARY KEY,
    -- Whose contact this is. Theirs alone: nobody else may read, add or remove it.
    owner_id        uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,

    -- The contact's own Cirava account, when they have one. ON DELETE SET NULL rather than CASCADE:
    -- if the contact deletes their Cirava account, the owner's note of who to call does not vanish
    -- from under them -- it degrades to the name and number they wrote, which is what somebody
    -- without the app would have been all along.
    account_id      uuid        REFERENCES accounts (id) ON DELETE SET NULL,

    -- What the owner calls them. Required, because a contact nobody can identify in a hurry is not
    -- a contact.
    display_name    text        NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 60),

    -- How to reach them outside Cirava. Stored as the owner typed it: normalising a phone number
    -- across every country this might run in is a way to turn a working number into a broken one.
    -- At least one of these or `account_id` must exist, or this row reaches nobody.
    phone           text        CHECK (phone IS NULL OR char_length(phone) BETWEEN 3 AND 32),
    email           text        CHECK (email IS NULL OR char_length(email) BETWEEN 3 AND 254),

    -- Their place in the order the owner wants them tried. Dense and unique per owner, so "first"
    -- is a fact rather than a tie broken by insertion time.
    position        integer     NOT NULL CHECK (position >= 0 AND position < 20),

    -- Whether this contact has agreed to be one, when they are a Cirava user and could be asked.
    -- `Unverified` is the honest state for somebody who was simply written down, and the product
    -- must never present an unverified contact as having accepted anything.
    verification    text        NOT NULL DEFAULT 'Unverified'
                                CHECK (verification IN ('Unverified', 'Pending', 'Verified', 'Declined')),
    verified_at     timestamptz,

    created_at      timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL,

    -- A contact must be reachable somehow.
    CHECK (account_id IS NOT NULL OR phone IS NOT NULL OR email IS NOT NULL),
    -- A verification time accompanies a settled verification and nothing else.
    CHECK ((verification IN ('Verified', 'Declined')) = (verified_at IS NOT NULL)),
    -- Only an account can be asked, so only an account can be anything but Unverified.
    CHECK (verification = 'Unverified' OR account_id IS NOT NULL)
);

-- One ordering per owner, enforced rather than hoped for. Deferrable so a reorder can move several
-- rows inside one transaction without tripping over itself halfway.
ALTER TABLE emergency_contacts
    ADD CONSTRAINT emergency_contacts_owner_position_unique
    UNIQUE (owner_id, position) DEFERRABLE INITIALLY DEFERRED;

-- The same person twice in one list is a mistake, not a preference.
CREATE UNIQUE INDEX emergency_contacts_owner_account_unique
    ON emergency_contacts (owner_id, account_id)
    WHERE account_id IS NOT NULL;

CREATE INDEX emergency_contacts_owner_idx ON emergency_contacts (owner_id, position);

-- Who was actually reached about what, which is the only basis on which the product may say a
-- contact was told.
--
-- Mirrors `safety_deliveries` deliberately: the same vocabulary, the same rule that `Sent` means the
-- server accepted responsibility and nothing more. An emergency contact reached by SMS through a
-- provider is `Sent` when the provider took it and `Delivered` only if the provider says so --
-- never because the row was written.
CREATE TABLE emergency_contact_deliveries (
    alert_id        uuid        NOT NULL REFERENCES safety_alerts (id) ON DELETE CASCADE,
    contact_id      uuid        NOT NULL REFERENCES emergency_contacts (id) ON DELETE CASCADE,
    -- Matches DeliveryStatus in the domain.
    status          text        NOT NULL CHECK (status IN ('Pending', 'Sent', 'Delivered', 'Failed', 'AwaitingRemoteCapability')),
    -- Why it failed, for a person asking "did my mum get told". Reason codes, never provider prose.
    reason          text        CHECK (reason IS NULL OR char_length(reason) BETWEEN 1 AND 60),
    updated_at      timestamptz NOT NULL,
    PRIMARY KEY (alert_id, contact_id)
);

CREATE INDEX emergency_contact_deliveries_contact_idx ON emergency_contact_deliveries (contact_id);
