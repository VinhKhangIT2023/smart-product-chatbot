CREATE TABLE checkout_quotes (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 account_id BIGINT NOT NULL,
 cart_id BIGINT NOT NULL,
 cart_version BIGINT NOT NULL,
 generation_id BIGINT NOT NULL,
 lines_json JSON NOT NULL,
 total_vnd DECIMAL(20,0) NOT NULL,
 valid_until DATETIME(6) NULL,
 consumed_order_id BIGINT NULL UNIQUE,
 created_at DATETIME(6) NOT NULL,
 FOREIGN KEY(account_id) REFERENCES accounts(id),
 FOREIGN KEY(cart_id) REFERENCES carts(id),
 FOREIGN KEY(generation_id) REFERENCES catalog_generations(id),
 CHECK(cart_version>=0 AND total_vnd>0 AND total_vnd<=9999999999),
 CHECK(JSON_TYPE(lines_json)='ARRAY' AND JSON_LENGTH(lines_json)>0),
 CHECK(valid_until IS NULL OR valid_until>=created_at)
) ENGINE=InnoDB;

CREATE TABLE orders (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 account_id BIGINT NOT NULL,
 generation_id BIGINT NOT NULL,
 checkout_operation_id BIGINT NOT NULL UNIQUE,
 recipient_name VARCHAR(120) NOT NULL,
 recipient_phone VARCHAR(32) NOT NULL,
 recipient_address TEXT NOT NULL,
 total_vnd DECIMAL(20,0) NOT NULL,
 currency CHAR(3) CHARACTER SET ascii NOT NULL DEFAULT 'VND',
 payment_state VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'PENDING',
 fulfillment_state VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'WAITING_PAYMENT',
 late_success BOOLEAN NOT NULL DEFAULT FALSE,
 created_at DATETIME(6) NOT NULL,
 expires_at DATETIME(6) NOT NULL,
 cancelled_at DATETIME(6) NULL,
 updated_at DATETIME(6) NOT NULL,
 FOREIGN KEY(account_id) REFERENCES accounts(id),
 FOREIGN KEY(generation_id) REFERENCES catalog_generations(id),
 FOREIGN KEY(checkout_operation_id) REFERENCES client_operations(id),
 CHECK(total_vnd>0 AND total_vnd<=9999999999 AND currency='VND'),
 CHECK(CHAR_LENGTH(TRIM(recipient_name)) BETWEEN 1 AND 120 AND CHAR_LENGTH(TRIM(recipient_phone)) BETWEEN 1 AND 32 AND CHAR_LENGTH(TRIM(recipient_address)) BETWEEN 1 AND 1000),
 CHECK(payment_state IN ('PENDING','SUCCEEDED','FAILED','CANCELLED','EXPIRED')),
 CHECK(fulfillment_state IN ('WAITING_PAYMENT','READY','NOT_STARTED','PAYMENT_EXCEPTION')),
 CHECK(expires_at>created_at),
 INDEX ix_orders_owner(account_id,id)
) ENGINE=InnoDB;
ALTER TABLE checkout_quotes ADD CONSTRAINT fk_quote_consumed_order FOREIGN KEY(consumed_order_id) REFERENCES orders(id);

CREATE TABLE order_items (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 order_id BIGINT NOT NULL,
 product_id BIGINT NOT NULL,
 revision_id BIGINT NOT NULL,
 product_public_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 title TEXT NOT NULL,
 attributes JSON NOT NULL,
 quantity BIGINT NOT NULL,
 unit_price_vnd DECIMAL(20,0) NOT NULL,
 line_total_vnd DECIMAL(20,0) NOT NULL,
 pricing_mode VARCHAR(16) CHARACTER SET ascii NOT NULL,
 fx_snapshot_id BIGINT NULL,
 FOREIGN KEY(order_id) REFERENCES orders(id),
 FOREIGN KEY(product_id) REFERENCES products(id),
 FOREIGN KEY(revision_id,product_id) REFERENCES product_revisions(id,product_id),
 FOREIGN KEY(fx_snapshot_id) REFERENCES fx_snapshots(id),
 UNIQUE(order_id,product_id),
 CHECK(quantity>0 AND unit_price_vnd>0 AND line_total_vnd=unit_price_vnd*quantity),
 CHECK(JSON_TYPE(attributes)='OBJECT'),
 CHECK(pricing_mode IN ('FIXED_VND','USD_DERIVED')),
 CHECK((pricing_mode='FIXED_VND' AND fx_snapshot_id IS NULL) OR (pricing_mode='USD_DERIVED' AND fx_snapshot_id IS NOT NULL))
) ENGINE=InnoDB;
CREATE TABLE stock_reservations (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 order_id BIGINT NOT NULL UNIQUE,
 state VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'HELD',
 held_at DATETIME(6) NOT NULL,
 expires_at DATETIME(6) NOT NULL,
 released_at DATETIME(6) NULL,
 consumed_at DATETIME(6) NULL,
 FOREIGN KEY(order_id) REFERENCES orders(id),
 CHECK(state IN ('HELD','RELEASED','CONSUMED')),
 CHECK(expires_at>held_at),
 CHECK((state='HELD' AND released_at IS NULL AND consumed_at IS NULL) OR (state='RELEASED' AND released_at IS NOT NULL AND consumed_at IS NULL) OR (state='CONSUMED' AND consumed_at IS NOT NULL)),
 INDEX ix_reservation_expiry(state,expires_at,id)
) ENGINE=InnoDB;
CREATE TABLE reservation_items (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 reservation_id BIGINT NOT NULL,
 product_id BIGINT NOT NULL,
 quantity BIGINT NOT NULL,
 FOREIGN KEY(reservation_id) REFERENCES stock_reservations(id),
 FOREIGN KEY(product_id) REFERENCES products(id),
 UNIQUE(reservation_id,product_id),
 CHECK(quantity>0)
) ENGINE=InnoDB;
CREATE TABLE payment_attempts (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 order_id BIGINT NOT NULL UNIQUE,
 provider VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'VNPAY_SANDBOX',
 txn_ref VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 amount_vnd DECIMAL(20,0) NOT NULL,
 currency CHAR(3) CHARACTER SET ascii NOT NULL DEFAULT 'VND',
 state VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'PENDING',
 provider_create_time CHAR(14) CHARACTER SET ascii NOT NULL,
 expires_at DATETIME(6) NOT NULL,
 provider_transaction_no VARCHAR(15) CHARACTER SET ascii NULL,
 succeeded_at DATETIME(6) NULL,
 FOREIGN KEY(order_id) REFERENCES orders(id),
 CHECK(provider='VNPAY_SANDBOX' AND currency='VND' AND amount_vnd>0 AND amount_vnd<=9999999999),
 CHECK(state IN ('PENDING','SUCCEEDED','FAILED','CANCELLED','EXPIRED')),
 CHECK(CHAR_LENGTH(provider_create_time)=14)
) ENGINE=InnoDB;
CREATE TABLE payment_events (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 attempt_id BIGINT NOT NULL,
 event_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 kind VARCHAR(32) CHARACTER SET ascii NOT NULL,
 verified BOOLEAN NOT NULL,
 occurred_at DATETIME(6) NOT NULL,
 FOREIGN KEY(attempt_id) REFERENCES payment_attempts(id)
) ENGINE=InnoDB;
ALTER TABLE stock_movements
 ADD COLUMN order_id BIGINT NULL,
 ADD COLUMN reservation_id BIGINT NULL,
 ADD CONSTRAINT fk_movement_order FOREIGN KEY(order_id) REFERENCES orders(id),
 ADD CONSTRAINT fk_movement_reservation FOREIGN KEY(reservation_id) REFERENCES stock_reservations(id);
ALTER TABLE client_operations
 DROP CHECK ck_client_operations_kind,
 ADD CONSTRAINT ck_client_operations_kind CHECK(kind IN ('CREATE_CATEGORY','CREATE_PRODUCT','CART_ADD','CHECKOUT'));
