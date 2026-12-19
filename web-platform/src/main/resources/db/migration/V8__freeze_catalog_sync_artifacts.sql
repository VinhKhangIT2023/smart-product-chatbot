CREATE TABLE catalog_manifests (
    generation_id BIGINT NOT NULL PRIMARY KEY,
    job_public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body MEDIUMBLOB NOT NULL,
    chunk_count INT NOT NULL,
    taxonomy_count INT NOT NULL,
    frozen_at DATETIME(6) NOT NULL,
    FOREIGN KEY (generation_id) REFERENCES catalog_generations(id),
    CHECK (OCTET_LENGTH(body) BETWEEN 1 AND 2097152),
    CHECK (chunk_count>=0 AND taxonomy_count BETWEEN 0 AND 10000)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE catalog_chunks (
    generation_id BIGINT NOT NULL,
    number INT NOT NULL,
    sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    body MEDIUMBLOB NOT NULL,
    product_count INT NOT NULL,
    PRIMARY KEY (generation_id,number),
    FOREIGN KEY (generation_id) REFERENCES catalog_manifests(generation_id),
    CHECK (number>=0 AND product_count>0),
    CHECK (OCTET_LENGTH(body) BETWEEN 1 AND 2097152)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
ALTER TABLE catalog_sync_jobs
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN phase VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'MANIFEST',
    ADD COLUMN next_chunk INT NOT NULL DEFAULT 0,
    ADD COLUMN publication_revision BIGINT NULL,
    ADD CHECK (revision>=0 AND next_chunk>=0),
    ADD CHECK (phase IN ('MANIFEST','CHUNKS','PREPARE','STATUS','WAIT_PROOF'));
