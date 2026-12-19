-- A frozen job may wait for upstream handoff. Do not expire it before the first worker request.
ALTER TABLE catalog_sync_jobs ADD COLUMN preparation_deadline_at DATETIME(6) NULL;
