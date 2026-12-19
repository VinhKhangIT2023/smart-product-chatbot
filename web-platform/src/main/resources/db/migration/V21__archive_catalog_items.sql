ALTER TABLE products ADD COLUMN archived_at DATETIME(6) NULL;
ALTER TABLE categories ADD COLUMN archived_at DATETIME(6) NULL;

ALTER TABLE catalog_admin_audit
    DROP CHECK catalog_admin_audit_chk_2,
    DROP CHECK catalog_admin_audit_chk_5,
    ADD CONSTRAINT ck_catalog_admin_action CHECK (
        action IN ('CREATE_PRODUCT','EDIT_PRODUCT','DISABLE','CREATE_CATEGORY','STOCK','ARCHIVE_PRODUCT','ARCHIVE_CATEGORY')
    ),
    ADD CONSTRAINT ck_catalog_admin_action_target CHECK (
        (action IN ('CREATE_CATEGORY','ARCHIVE_CATEGORY') AND target_category_id IS NOT NULL)
        OR (action NOT IN ('CREATE_CATEGORY','ARCHIVE_CATEGORY') AND target_product_id IS NOT NULL)
    );
