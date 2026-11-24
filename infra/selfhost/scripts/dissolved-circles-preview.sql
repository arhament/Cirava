-- What the purge of dissolved circles (CircleService.purgeDissolved) would remove, and when. Read only.
--   docker exec -i cirava-db-1 psql -U cirava_migrator -d cirava -x -f - < scripts/dissolved-circles-preview.sql
BEGIN TRANSACTION READ ONLY;
SELECT c.id, c.lifecycle, c.created_at::date AS created, c.updated_at AS dissolved, (c.updated_at + interval '30 days') AS would_go,
 (SELECT count(*) FROM memberships m WHERE m.circle_id=c.id AND m.state IN ('Invited','Pending','Active','Suspended')) AS people_in,
 (SELECT count(*) FROM memberships m WHERE m.circle_id=c.id) AS memberships,
 (SELECT count(*) FROM invitations x WHERE x.circle_id=c.id) AS invitations,
 (SELECT count(*) FROM circle_events x WHERE x.circle_id=c.id) AS history,
 (SELECT count(*) FROM gatherings x WHERE x.circle_id=c.id) AS gatherings,
 (SELECT count(*) FROM tasks x WHERE x.circle_id=c.id) AS tasks,
 (SELECT count(*) FROM shopping_lists x WHERE x.circle_id=c.id) AS lists,
 (SELECT count(*) FROM shopping_items i JOIN shopping_lists x ON x.id=i.list_id WHERE x.circle_id=c.id) AS items,
 (SELECT count(*) FROM birthdays x WHERE x.circle_id=c.id) AS birthdays,
 (SELECT count(*) FROM announcements x WHERE x.circle_id=c.id) AS notes,
 (SELECT count(*) FROM conversations x WHERE x.circle_id=c.id) AS conversations,
 (SELECT count(*) FROM messages g JOIN conversations x ON x.id=g.conversation_id WHERE x.circle_id=c.id) AS messages,
 (SELECT count(*) FROM location_grants x WHERE x.circle_id=c.id) AS grants,
 (SELECT count(*) FROM safety_sessions x WHERE x.circle_id=c.id) AS checkins,
 (SELECT count(*) FROM safety_alerts x WHERE x.circle_id=c.id) AS alerts,
 (SELECT count(*) FROM automations x WHERE x.circle_id=c.id) AS automations
FROM circles c WHERE c.lifecycle <> 'active' ORDER BY c.updated_at;
SELECT count(*) AS due_today FROM circles c WHERE c.lifecycle='dissolved' AND c.updated_at <= now() - interval '30 days';
COMMIT;
