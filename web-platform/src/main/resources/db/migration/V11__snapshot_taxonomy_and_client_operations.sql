CREATE TABLE generation_categories (
    generation_id BIGINT NOT NULL,
    category_id BIGINT NOT NULL,
    PRIMARY KEY (generation_id,category_id),
    FOREIGN KEY (generation_id) REFERENCES catalog_generations(id),
    FOREIGN KEY (category_id) REFERENCES categories(id)
) ENGINE=InnoDB;

-- Existing web generations have the same Dataset1 taxonomy, verified before migration.
-- Frozen manifest/chunk bytes are never rewritten by this membership backfill.
INSERT INTO generation_categories(generation_id,category_id)
    SELECT g.id,c.id FROM catalog_generations g CROSS JOIN categories c;

CREATE TABLE client_operations (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    owner_scope VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    kind VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_key CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_reference VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_json JSON NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE (owner_scope,kind,operation_key),
    CHECK (kind IN ('CREATE_CATEGORY','CREATE_PRODUCT')),
    CHECK (state='DONE' AND JSON_TYPE(result_json)='OBJECT')
) ENGINE=InnoDB;
