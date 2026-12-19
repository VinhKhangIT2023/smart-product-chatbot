CREATE TABLE guest_carts (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    last_used_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    consumed_at DATETIME(6) NULL,
    merged_account_id BIGINT NULL,
    FOREIGN KEY (merged_account_id) REFERENCES accounts(id),
    CHECK (expires_at > last_used_at),
    CHECK ((consumed_at IS NULL) = (merged_account_id IS NULL))
) ENGINE=InnoDB;

CREATE TABLE carts (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id BIGINT NULL,
    guest_cart_id BIGINT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    active_owner_key VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (CASE WHEN state='ACTIVE' THEN
            CASE WHEN account_id IS NOT NULL THEN CONCAT('MEMBER:',account_id)
                 ELSE CONCAT('GUEST:',guest_cart_id) END ELSE NULL END) STORED,
    FOREIGN KEY (account_id) REFERENCES accounts(id),
    FOREIGN KEY (guest_cart_id) REFERENCES guest_carts(id),
    UNIQUE (active_owner_key),
    CHECK ((account_id IS NULL) <> (guest_cart_id IS NULL)),
    CHECK (state IN ('ACTIVE','MERGED')),
    CHECK (state <> 'MERGED' OR guest_cart_id IS NOT NULL),
    CHECK (version >= 0)
) ENGINE=InnoDB;

CREATE TABLE cart_items (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    cart_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    quantity BIGINT NOT NULL,
    item_version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (cart_id) REFERENCES carts(id),
    FOREIGN KEY (product_id) REFERENCES products(id),
    UNIQUE (cart_id,product_id),
    CHECK (quantity > 0),
    CHECK (item_version >= 0)
) ENGINE=InnoDB;

-- Preflight confirmed this exact existing CHECK in both dedicated schemas.
-- One atomic ALTER retains the two existing kinds and adds only W14's receipt kind.
ALTER TABLE client_operations
    DROP CHECK client_operations_chk_1,
    ADD CONSTRAINT ck_client_operations_kind CHECK (kind IN ('CREATE_CATEGORY','CREATE_PRODUCT','CART_ADD'));
