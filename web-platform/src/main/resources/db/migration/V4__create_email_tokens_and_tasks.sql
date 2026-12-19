CREATE TABLE account_tokens (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 account_id BIGINT NOT NULL,
 purpose VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 issued_security_revision BIGINT NOT NULL,
 issued_claim_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 issued_at DATETIME(6) NOT NULL,
 expires_at DATETIME(6) NOT NULL,
 consumed_at DATETIME(6) NULL,
 revoked_at DATETIME(6) NULL,
 CONSTRAINT uq_account_token_hash UNIQUE(token_hash),
 CONSTRAINT fk_token_account FOREIGN KEY(account_id) REFERENCES accounts(id),
 CONSTRAINT ck_token_purpose CHECK(purpose IN ('VERIFY_EMAIL','RESET_PASSWORD')),
 CONSTRAINT ck_token_revision CHECK(issued_security_revision>=0),
 CONSTRAINT ck_token_expiry CHECK(expires_at>issued_at),
 CONSTRAINT ck_token_single_terminal CHECK(consumed_at IS NULL OR revoked_at IS NULL),
 INDEX ix_token_account_purpose(account_id,purpose),
 INDEX ix_token_claim(issued_claim_id)
) ENGINE=InnoDB;

CREATE TABLE mail_tasks (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 account_id BIGINT NOT NULL,
 purpose VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 requested_security_revision BIGINT NOT NULL,
 attempt_count INT NOT NULL DEFAULT 0,
 requested_at DATETIME(6) NOT NULL,
 next_attempt_at DATETIME(6) NULL,
 lease_owner CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 lease_until DATETIME(6) NULL,
 sent_at DATETIME(6) NULL,
 completed_at DATETIME(6) NULL,
 error_code VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NULL,
 active_scope VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin
   GENERATED ALWAYS AS (CASE WHEN state IN ('QUEUED','SENDING','RETRY')
     THEN CONCAT(account_id,':',purpose) ELSE NULL END) STORED,
 CONSTRAINT uq_mail_public_id UNIQUE(public_id),
 CONSTRAINT uq_mail_pending_scope UNIQUE(active_scope),
 CONSTRAINT fk_mail_account FOREIGN KEY(account_id) REFERENCES accounts(id),
 CONSTRAINT ck_mail_purpose CHECK(purpose IN ('VERIFY_EMAIL','RESET_PASSWORD')),
 CONSTRAINT ck_mail_state CHECK(state IN ('QUEUED','SENDING','SENT','RETRY','FAILED')),
 CONSTRAINT ck_mail_attempts CHECK(attempt_count BETWEEN 0 AND 3),
 CONSTRAINT ck_mail_revision CHECK(requested_security_revision>=0),
 CONSTRAINT ck_mail_lease CHECK((state='SENDING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
   OR (state<>'SENDING' AND lease_owner IS NULL AND lease_until IS NULL)),
 CONSTRAINT ck_mail_terminal CHECK((state IN ('SENT','FAILED') AND completed_at IS NOT NULL)
   OR (state NOT IN ('SENT','FAILED') AND completed_at IS NULL)),
 CONSTRAINT ck_mail_sent CHECK((state='SENT' AND sent_at IS NOT NULL) OR (state<>'SENT' AND sent_at IS NULL)),
 INDEX ix_mail_account_requests(account_id,purpose,requested_at),
 INDEX ix_mail_due(state,next_attempt_at,lease_until)
) ENGINE=InnoDB;
