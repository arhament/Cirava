-- Route deviation, a third alert cause (Phase 18, 18-D; docs/adr/0047).
--
-- A watched journey that leaves the route it set out on raises `RouteDeviation`, naming its session
-- the way `MissedCheckIn` does. The two CHECKs that enumerated V012's causes are replaced, and V018's
-- "one alert per session" becomes "one alert per session *per cause*": a journey can deviate and later
-- also miss its deadline, and those are two facts a family should see, not one overwriting the other.
ALTER TABLE safety_alerts DROP CONSTRAINT safety_alerts_cause_check;
ALTER TABLE safety_alerts ADD CONSTRAINT safety_alerts_cause_check
    CHECK (cause IN ('MissedCheckIn', 'HelpRequested', 'RouteDeviation'));

-- Exactly the session-bound causes carry a session.
ALTER TABLE safety_alerts DROP CONSTRAINT safety_alerts_check;
ALTER TABLE safety_alerts ADD CONSTRAINT safety_alerts_session_check
    CHECK ((cause IN ('MissedCheckIn', 'RouteDeviation')) = (session_id IS NOT NULL));

DROP INDEX safety_alerts_one_per_session;
CREATE UNIQUE INDEX safety_alerts_one_per_session_cause ON safety_alerts (session_id, cause) WHERE session_id IS NOT NULL;
