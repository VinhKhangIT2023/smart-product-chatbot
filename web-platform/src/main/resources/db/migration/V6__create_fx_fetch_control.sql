ALTER TABLE fx_snapshots
 ADD COLUMN provider_uri VARCHAR(255) NULL,
 ADD COLUMN time_eol_unix BIGINT NULL,
 ADD CONSTRAINT ck_fx_eol CHECK(time_eol_unix IS NULL OR time_eol_unix>=0),
 ADD CONSTRAINT uq_fx_source_response UNIQUE(provider,source_updated_at,response_hash);

CREATE TABLE fx_fetch_control (
 id TINYINT NOT NULL PRIMARY KEY,
 state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 revision BIGINT NOT NULL DEFAULT 0,
 lease_owner CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 lease_until DATETIME(6) NULL,
 last_attempt_at DATETIME(6) NULL,
 next_attempt_at DATETIME(6) NOT NULL,
 failure_count INT NOT NULL DEFAULT 0,
 error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
 last_snapshot_id BIGINT NULL,
 stage_pending BOOLEAN NOT NULL DEFAULT FALSE,
 last_generation_id BIGINT NULL,
 CONSTRAINT ck_fx_control_singleton CHECK(id=1 AND revision>=0),
 CONSTRAINT ck_fx_control_state CHECK(state IN ('IDLE','FETCHING')),
 CONSTRAINT ck_fx_control_failures CHECK(failure_count BETWEEN 0 AND 3),
 CONSTRAINT ck_fx_control_lease CHECK((state='FETCHING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
   OR (state='IDLE' AND lease_owner IS NULL AND lease_until IS NULL)),
 CONSTRAINT ck_fx_stage_source CHECK(NOT stage_pending OR last_snapshot_id IS NOT NULL),
 CONSTRAINT fk_fx_control_snapshot FOREIGN KEY(last_snapshot_id) REFERENCES fx_snapshots(id),
 CONSTRAINT fk_fx_control_generation FOREIGN KEY(last_generation_id) REFERENCES catalog_generations(id)
) ENGINE=InnoDB;
INSERT INTO fx_fetch_control(id,state,next_attempt_at) VALUES(1,'IDLE',UTC_TIMESTAMP(6));
