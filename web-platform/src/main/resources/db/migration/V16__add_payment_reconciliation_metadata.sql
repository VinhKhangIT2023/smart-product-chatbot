ALTER TABLE payment_events
 ADD COLUMN provider_response_code CHAR(2) CHARACTER SET ascii NULL,
 ADD COLUMN transaction_status CHAR(2) CHARACTER SET ascii NULL,
 ADD COLUMN provider_transaction_no VARCHAR(15) CHARACTER SET ascii NULL,
 ADD COLUMN provider_paid_at DATETIME(6) NULL;

CREATE TABLE payment_query_jobs (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 attempt_id BIGINT NOT NULL UNIQUE,
 state VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'QUEUED',
 attempts INT NOT NULL DEFAULT 0,
 revision BIGINT NOT NULL DEFAULT 0,
 next_at DATETIME(6) NOT NULL,
 deadline DATETIME(6) NOT NULL,
 lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 lease_until DATETIME(6) NULL,
 request_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL UNIQUE,
 last_code VARCHAR(64) CHARACTER SET ascii NULL,
 created_at DATETIME(6) NOT NULL,
 updated_at DATETIME(6) NOT NULL,
 FOREIGN KEY(attempt_id) REFERENCES payment_attempts(id),
 CHECK(state IN ('QUEUED','RUNNING','DONE','EXHAUSTED')),
 CHECK(attempts BETWEEN 0 AND 8 AND revision>=0),
 CHECK(deadline>created_at),
 CHECK((state='RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL AND request_id IS NOT NULL) OR (state<>'RUNNING' AND lease_token IS NULL AND lease_until IS NULL)),
 INDEX ix_payment_query_due(state,next_at,lease_until,id)
) ENGINE=InnoDB;

-- Old attempts are preserved. The preflight found none; this is compatible if a hold was created later.
INSERT INTO payment_query_jobs(attempt_id,next_at,deadline,created_at,updated_at)
 SELECT id,expires_at,expires_at+INTERVAL 24 HOUR,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
 FROM payment_attempts WHERE state<>'SUCCEEDED' AND expires_at+INTERVAL 24 HOUR>UTC_TIMESTAMP(6);
