CREATE TABLE product_feedback (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    turn_id BIGINT NOT NULL,
    returned_product_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    suitable BOOLEAN NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE (turn_id,returned_product_id),
    FOREIGN KEY (turn_id) REFERENCES chat_turns(id),
    CHECK (CHAR_LENGTH(returned_product_id) BETWEEN 1 AND 64),
    CHECK (suitable IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
