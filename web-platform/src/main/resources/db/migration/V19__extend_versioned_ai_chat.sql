-- Approved P5-A / ADR0011. Explicit staging migration only in AIU-05.
-- Preconditions: exact staging UUID/TLS, V1-V18 checksums and constraint clauses
-- equal preflight02.json; stop on mismatch. No history rewrite/down migration.
ALTER TABLE conversations
    ADD COLUMN ai_binding_json JSON NULL,
    ADD CONSTRAINT ck_conversation_aiu05_binding CHECK
        (ai_binding_json IS NULL OR JSON_TYPE(ai_binding_json)='OBJECT');

ALTER TABLE chat_turns
    DROP CHECK chat_turns_chk_4,
    DROP CHECK chat_turns_chk_7,
    MODIFY COLUMN error_code VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN protocol_version SMALLINT NULL,
    ADD COLUMN web_publication_revision BIGINT NULL,
    ADD COLUMN ai_binding_json JSON NULL,
    ADD COLUMN trace_safe_json JSON NULL,
    ADD CONSTRAINT ck_turn_aiu05_status CHECK
        (status IN ('PROCESSING','COMPLETED','REJECTED','FAILED','UNKNOWN')),
    ADD CONSTRAINT ck_turn_aiu05_action CHECK
        (action IS NULL OR action IN ('ASK_HARD_SLOT','ASK_SOFT_SLOT','SEARCH_PRODUCTS','END_SESSION',
          'PRODUCT_DETAILS','CLARIFY_PRODUCT','CLARIFY_CATEGORY','CLARIFY_COLOR','CLARIFY_MATERIAL',
          'CLARIFY_NEED','CATALOG_EXHAUSTED','RETRY')),
    ADD CONSTRAINT ck_turn_aiu05_protocol CHECK (protocol_version IS NULL OR protocol_version=2),
    ADD CONSTRAINT ck_turn_aiu05_web_revision CHECK
        (web_publication_revision IS NULL OR web_publication_revision>=0),
    ADD CONSTRAINT ck_turn_aiu05_binding CHECK
        (ai_binding_json IS NULL OR JSON_TYPE(ai_binding_json)='OBJECT'),
    ADD CONSTRAINT ck_turn_aiu05_trace CHECK
        (trace_safe_json IS NULL OR (JSON_TYPE(trace_safe_json)='OBJECT'
          AND OCTET_LENGTH(CAST(trace_safe_json AS CHAR CHARACTER SET utf8mb4))<=65536));

ALTER TABLE turn_recommendations
    DROP CHECK turn_recommendations_chk_5,
    MODIFY COLUMN match_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT ck_recommendation_aiu05_match CHECK
        (match_type IS NULL OR match_type IN ('exact','near','hard_match'));
