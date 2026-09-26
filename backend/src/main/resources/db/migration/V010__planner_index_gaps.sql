-- Phase 15 checkpoint G: three index gaps the performance audit found (docs/adr/0044).
--
-- Nothing here changes behaviour. Each of these queries was correct and unindexed, which on a
-- small table is invisible and on a growing one is the thing that gets slow first. They are
-- separated from V007 because a migration that has been applied is never edited.

-- The attendee list's read: every arrival share for one gathering, whatever its state. The
-- existing unique index is partial on 'Granted' and cannot serve it, because the state has to
-- be read rather than assumed - the difference between a grant that was revoked and one that
-- never existed is what lets the evaluator give an honest reason.
CREATE INDEX gathering_shares_gathering_idx ON gathering_shares (gathering_id);

-- The expiry sweep's read, which runs every five minutes for the life of the deployment.
-- Partial, because a share with no end never appears in it and a share that has already
-- ended never appears again.
CREATE INDEX gathering_shares_due_idx ON gathering_shares (expires_at)
    WHERE state = 'Granted' AND expires_at IS NOT NULL;

-- The retention worker's read: gatherings that were called off long enough ago to drop.
-- Partial, because the overwhelming majority of gatherings were never cancelled.
CREATE INDEX gatherings_cancelled_idx ON gatherings (cancelled_at) WHERE cancelled_at IS NOT NULL;
