-- ---------------------------------------------------------------------------------------------
-- Refresh confirmation (2026-12-05, docs/security/2026-12-refresh-reuse-signout.md). Additive only.
--   refresh_confirmed_at: when the pair issued by the latest rotation was first used — a request
--     with its access token. NULL from a rotation until then. While it is NULL the retired token is
--     the only credential anyone has shown, so presenting it again is a retry after a lost answer,
--     not a copy; once it is set, the retired token means a copy exists and revokes the session.
--   No backfill: a session live at deploy confirms itself on its next authenticated request.
ALTER TABLE sessions ADD COLUMN refresh_confirmed_at timestamptz;
