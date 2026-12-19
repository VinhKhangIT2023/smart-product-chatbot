ALTER TABLE catalog_sync_jobs
    DROP CHECK catalog_sync_jobs_chk_1,
    ADD CONSTRAINT ck_catalog_sync_job_state CHECK (
        state IN ('QUEUED','UPLOADING','PREPARING','READY','SWITCHING','DONE','RETRY','FAILED','SUPERSEDED')
    );
