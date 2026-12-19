CREATE TABLE catalog_admin_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    target_product_id BIGINT NULL,
    target_category_id BIGINT NULL,
    action VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    before_safe JSON NULL,
    after_safe JSON NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    FOREIGN KEY (actor_id) REFERENCES accounts(id),
    FOREIGN KEY (target_product_id) REFERENCES products(id),
    FOREIGN KEY (target_category_id) REFERENCES categories(id),
    CHECK ((target_product_id IS NULL) <> (target_category_id IS NULL)),
    CHECK (action IN ('CREATE_PRODUCT','EDIT_PRODUCT','DISABLE','CREATE_CATEGORY','STOCK')),
    CHECK (before_safe IS NULL OR JSON_TYPE(before_safe)='OBJECT'),
    CHECK (JSON_TYPE(after_safe)='OBJECT'),
    CHECK ((action='CREATE_CATEGORY' AND target_category_id IS NOT NULL)
        OR (action<>'CREATE_CATEGORY' AND target_product_id IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE stock_movements (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    product_id BIGINT NOT NULL,
    actor_id BIGINT NULL,
    kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    delta_on_hand BIGINT NOT NULL,
    delta_reserved BIGINT NOT NULL,
    event_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    occurred_at DATETIME(6) NOT NULL,
    reason VARCHAR(200) NULL,
    FOREIGN KEY (product_id) REFERENCES products(id),
    FOREIGN KEY (actor_id) REFERENCES accounts(id),
    CHECK (kind IN ('ADMIN_ADJUST','HOLD','RELEASE','CONSUME','LATE_CONSUME')),
    CHECK (kind<>'ADMIN_ADJUST' OR (actor_id IS NOT NULL AND reason IS NOT NULL AND CHAR_LENGTH(TRIM(reason))>0 AND delta_reserved=0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
