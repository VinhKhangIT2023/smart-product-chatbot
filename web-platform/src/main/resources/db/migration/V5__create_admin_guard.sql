CREATE TABLE admin_guard (
 id TINYINT NOT NULL PRIMARY KEY,
 revision BIGINT NOT NULL DEFAULT 0,
 bootstrap_account_id BIGINT NULL,
 bootstrap_completed_at DATETIME(6) NULL,
 CONSTRAINT ck_admin_guard_singleton CHECK(id=1),
 CONSTRAINT ck_admin_guard_revision CHECK(revision>=0),
 CONSTRAINT ck_admin_bootstrap_marker CHECK((bootstrap_account_id IS NULL AND bootstrap_completed_at IS NULL)
   OR (bootstrap_account_id IS NOT NULL AND bootstrap_completed_at IS NOT NULL)),
 CONSTRAINT uq_admin_bootstrap_account UNIQUE(bootstrap_account_id),
 CONSTRAINT fk_admin_bootstrap_account FOREIGN KEY(bootstrap_account_id) REFERENCES accounts(id)
) ENGINE=InnoDB;
INSERT INTO admin_guard(id,revision) VALUES(1,0);
