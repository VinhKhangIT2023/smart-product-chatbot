CREATE TABLE admin_audit (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 actor_id BIGINT NOT NULL,
 target_account_id BIGINT NOT NULL,
 action VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 before_role VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
 after_role VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 before_locked BOOLEAN NULL,
 after_locked BOOLEAN NOT NULL,
 occurred_at DATETIME(6) NOT NULL,
 request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 CONSTRAINT fk_admin_audit_actor FOREIGN KEY(actor_id) REFERENCES accounts(id),
 CONSTRAINT fk_admin_audit_target FOREIGN KEY(target_account_id) REFERENCES accounts(id),
 CONSTRAINT ck_account_audit_action CHECK(action IN ('CREATE','ROLE','LOCK','UNLOCK')),
 CONSTRAINT ck_account_audit_roles CHECK((before_role IS NULL OR before_role IN ('MEMBER','ADMIN')) AND after_role IN ('MEMBER','ADMIN')),
 CONSTRAINT ck_account_audit_before CHECK((action='CREATE' AND before_role IS NULL AND before_locked IS NULL)
   OR (action<>'CREATE' AND before_role IS NOT NULL AND before_locked IS NOT NULL)),
 INDEX ix_account_audit_target_time(target_account_id,occurred_at),
 INDEX ix_account_audit_actor_time(actor_id,occurred_at)
) ENGINE=InnoDB;
