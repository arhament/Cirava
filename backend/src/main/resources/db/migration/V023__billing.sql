-- ---------------------------------------------------------------------------------------------
-- Membership (docs/adr/0052): one row per Google Play subscription purchase this server verified.
--
-- The row is a cache of what Play said, never a claim the phone made: it is written only after
-- the Play Developer API answered for this token, and refreshed from Play (never from a
-- notification's payload) whenever Play tells us something changed. Entitlement is computed
-- from it at read time, so a lapse needs no job to take effect.
--
-- Nothing safety-related reads this table. A person without a row has every safety feature.
CREATE TABLE billing_purchases (
    purchase_token        text        PRIMARY KEY CHECK (char_length(purchase_token) BETWEEN 1 AND 512),
    -- ON DELETE CASCADE: deleting an account deletes our copy; Google keeps the order record it owns.
    account_id            uuid        NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    product_id            text        NOT NULL CHECK (product_id IN ('cirava_plus', 'cirava_plus_family')),
    state                 text        NOT NULL CHECK (state IN ('active', 'in_grace_period', 'on_hold', 'paused', 'canceled', 'expired', 'pending', 'unknown')),
    expires_at            timestamptz,
    auto_renewing         boolean     NOT NULL DEFAULT false,
    acknowledged          boolean     NOT NULL DEFAULT false,
    test_purchase         boolean     NOT NULL DEFAULT false,
    -- An upgrade or resubscription names the token it replaces; the replaced row stops counting.
    superseded_by         text,
    -- Family plan only: the circle it covers. Set null if the circle goes.
    family_circle_id      uuid        REFERENCES circles (id) ON DELETE SET NULL,
    verified_at           timestamptz NOT NULL,
    created_at            timestamptz NOT NULL,
    updated_at            timestamptz NOT NULL,
    CONSTRAINT billing_family_only_on_family_product CHECK (family_circle_id IS NULL OR product_id = 'cirava_plus_family')
);
CREATE INDEX billing_purchases_account_idx ON billing_purchases (account_id);
CREATE INDEX billing_purchases_family_idx ON billing_purchases (family_circle_id) WHERE family_circle_id IS NOT NULL;
