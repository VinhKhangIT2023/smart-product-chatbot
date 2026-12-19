CREATE TABLE categories (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    parent_id BIGINT NULL,
    name VARCHAR(255) NOT NULL,
    normalized_path TEXT NOT NULL,
    path_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_by BIGINT NULL,
    row_version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    FOREIGN KEY (parent_id) REFERENCES categories(id),
    FOREIGN KEY (created_by) REFERENCES accounts(id),
    CHECK (state IN ('PENDING','ACTIVE')),
    CHECK (source IN ('DATASET1','ADMIN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE products (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    product_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    source VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    immediate_disabled BOOLEAN NOT NULL DEFAULT FALSE,
    desired_revision_id BIGINT NULL,
    created_by BIGINT NULL,
    source_locator TEXT NULL,
    row_version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    FOREIGN KEY (created_by) REFERENCES accounts(id),
    CHECK (source IN ('DATASET1','ADMIN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE product_revisions (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    product_id BIGINT NOT NULL,
    revision_no BIGINT NOT NULL,
    category_id BIGINT NOT NULL,
    title TEXT NOT NULL,
    description TEXT NULL,
    attributes JSON NOT NULL,
    source_price_usd DECIMAL(24,12) NULL,
    pricing_mode VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    fixed_price_vnd DECIMAL(20,0) NULL,
    actor_id BIGINT NULL,
    source_artifact_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE (product_id,revision_no),
    UNIQUE (id,product_id),
    FOREIGN KEY (product_id) REFERENCES products(id),
    FOREIGN KEY (category_id) REFERENCES categories(id),
    FOREIGN KEY (actor_id) REFERENCES accounts(id),
    CHECK (revision_no > 0),
    CHECK (JSON_TYPE(attributes) = 'OBJECT'),
    CHECK ((pricing_mode='USD_DERIVED' AND source_price_usd IS NOT NULL AND source_price_usd>0 AND fixed_price_vnd IS NULL)
        OR (pricing_mode='FIXED_VND' AND fixed_price_vnd IS NOT NULL AND fixed_price_vnd>0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
ALTER TABLE products ADD CONSTRAINT fk_products_desired_revision
    FOREIGN KEY (desired_revision_id,id) REFERENCES product_revisions(id,product_id);

CREATE TABLE media_assets (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    storage_key VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    content_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    byte_size BIGINT NOT NULL,
    sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    uploaded_by BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    FOREIGN KEY (uploaded_by) REFERENCES accounts(id),
    CHECK (content_type IN ('image/jpeg','image/png')),
    CHECK (byte_size > 0 AND byte_size <= 5242880),
    CHECK (state IN ('STAGED','AVAILABLE','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE product_media (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    revision_id BIGINT NOT NULL,
    asset_id BIGINT NULL,
    external_https_url TEXT NULL,
    position INT NOT NULL,
    UNIQUE (revision_id,position),
    FOREIGN KEY (revision_id) REFERENCES product_revisions(id),
    FOREIGN KEY (asset_id) REFERENCES media_assets(id),
    CHECK ((asset_id IS NULL) <> (external_https_url IS NULL)),
    CHECK (position BETWEEN 0 AND 9)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE fx_snapshots (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    provider VARCHAR(64) NOT NULL,
    base CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    quote CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    rate DECIMAL(24,12) NOT NULL,
    source_updated_at DATETIME(6) NOT NULL,
    next_update_at DATETIME(6) NULL,
    fetched_at DATETIME(6) NOT NULL,
    response_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    CHECK (base='USD' AND quote='VND' AND rate>0),
    CHECK (state IN ('VALIDATED','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE catalog_generations (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    parent_id BIGINT NULL,
    fx_snapshot_id BIGINT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    manifest_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    product_count BIGINT NOT NULL,
    schema_version VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    proof_json JSON NULL,
    prepared_at DATETIME(6) NULL,
    activated_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    FOREIGN KEY (parent_id) REFERENCES catalog_generations(id),
    FOREIGN KEY (fx_snapshot_id) REFERENCES fx_snapshots(id),
    CHECK (product_count>=0),
    CHECK (state IN ('STAGED','PREPARING','READY','ACTIVE','RETIRED','FAILED')),
    CHECK (proof_json IS NULL OR JSON_TYPE(proof_json)='OBJECT'),
    CHECK (state NOT IN ('READY','ACTIVE','RETIRED') OR (manifest_hash IS NOT NULL AND proof_json IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE generation_products (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    generation_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    revision_id BIGINT NOT NULL,
    effective_price_vnd DECIMAL(20,0) NULL,
    fx_snapshot_id BIGINT NULL,
    sellable BOOLEAN NOT NULL,
    UNIQUE (generation_id,product_id),
    FOREIGN KEY (generation_id) REFERENCES catalog_generations(id),
    FOREIGN KEY (product_id) REFERENCES products(id),
    FOREIGN KEY (revision_id,product_id) REFERENCES product_revisions(id,product_id),
    FOREIGN KEY (fx_snapshot_id) REFERENCES fx_snapshots(id),
    CHECK (effective_price_vnd IS NULL OR effective_price_vnd>0),
    CHECK (NOT sellable OR effective_price_vnd IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE catalog_sync_jobs (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    generation_id BIGINT NOT NULL UNIQUE,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    lease_owner CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    lease_until DATETIME(6) NULL,
    next_attempt_at DATETIME(6) NULL,
    error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    FOREIGN KEY (generation_id) REFERENCES catalog_generations(id),
    CHECK (state IN ('QUEUED','UPLOADING','PREPARING','READY','SWITCHING','DONE','RETRY','FAILED')),
    CHECK (attempts>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE publication_control (
    id BIGINT NOT NULL PRIMARY KEY,
    active_generation_id BIGINT NULL,
    switching_job_id BIGINT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (active_generation_id) REFERENCES catalog_generations(id),
    FOREIGN KEY (switching_job_id) REFERENCES catalog_sync_jobs(id),
    CHECK (id=1 AND revision>=0),
    CHECK (state IN ('BOOTSTRAP','AVAILABLE','SWITCHING','ERROR')),
    CHECK (state<>'AVAILABLE' OR active_generation_id IS NOT NULL),
    CHECK (state<>'SWITCHING' OR switching_job_id IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO publication_control(id,state,revision) VALUES (1,'BOOTSTRAP',0);

CREATE TABLE inventory (
    product_id BIGINT NOT NULL PRIMARY KEY,
    on_hand BIGINT NOT NULL,
    reserved BIGINT NOT NULL DEFAULT 0,
    stock_version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (product_id) REFERENCES products(id),
    CHECK (on_hand>=0 AND reserved>=0 AND reserved<=on_hand AND stock_version>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE catalog_imports (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    artifact_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    artifact_name VARCHAR(255) NOT NULL,
    generation_id BIGINT NOT NULL UNIQUE,
    record_count BIGINT NOT NULL,
    initial_stock_on_hand BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    FOREIGN KEY (generation_id) REFERENCES catalog_generations(id),
    CHECK (record_count>0 AND initial_stock_on_hand>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
