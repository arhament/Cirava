-- ---------------------------------------------------------------------------------------------
-- Battery level with the latest point (2026-11-29): the sharer's phone sends its battery percentage and whether it
-- is charging with each position; viewers who may see the position see it too, under the same grant. Kept on the
-- latest row only (not in location_history), and kept when a point arrives without it, dated by battery_at so a
-- reader can tell an old reading from a current one. Deleted with the row when the person stops sharing.
ALTER TABLE latest_locations
    ADD COLUMN battery_percent  smallint CHECK (battery_percent BETWEEN 0 AND 100),
    ADD COLUMN battery_charging boolean,
    ADD COLUMN battery_at       timestamptz,
    ADD CONSTRAINT latest_locations_battery_together CHECK ((battery_percent IS NULL) = (battery_at IS NULL));

-- A person's recent trail, readable by somebody they share with (2026-11-29): only points captured since that
-- grant began, within the existing retention (one day). Each read is audited, without a coordinate.
ALTER TABLE location_audit DROP CONSTRAINT location_audit_action_check;
ALTER TABLE location_audit ADD CONSTRAINT location_audit_action_check CHECK (action IN ('ShareGranted', 'ShareRevoked', 'ShareExpired', 'PublishingStarted', 'PublishingStopped', 'ViewDenied', 'SubscriptionDenied', 'HistoryDeleted', 'HistoryViewed'));
