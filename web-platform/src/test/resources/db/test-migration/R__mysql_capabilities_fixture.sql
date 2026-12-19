-- Synthetic W02 fixture, packaged only on the test classpath / isolated test DB.
-- Test transactions roll back their rows; no drop/reset of existing schemas or tables.
CREATE TABLE w02_probe_parent (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    label VARCHAR(120) NOT NULL UNIQUE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE w02_probe_child (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    parent_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount DECIMAL(24,12) NOT NULL,
    recorded_at DATETIME(6) NOT NULL,
    payload JSON NOT NULL,
    enabled BOOLEAN NOT NULL,
    active_parent CHAR(36) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN enabled THEN parent_id ELSE NULL END) STORED,
    CONSTRAINT w02_probe_amount_positive CHECK (amount > 0),
    CONSTRAINT w02_probe_parent_fk FOREIGN KEY (parent_id) REFERENCES w02_probe_parent(id),
    CONSTRAINT w02_probe_active_unique UNIQUE (active_parent)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
