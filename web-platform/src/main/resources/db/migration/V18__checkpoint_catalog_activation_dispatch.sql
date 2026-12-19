-- Persist before POST: after a crash/timeout the next owner reads /active first.
-- Existing jobs have not dispatched activation; the publisher starts with GET.
ALTER TABLE catalog_sync_jobs
    ADD COLUMN activation_requested BOOLEAN NOT NULL DEFAULT FALSE;
