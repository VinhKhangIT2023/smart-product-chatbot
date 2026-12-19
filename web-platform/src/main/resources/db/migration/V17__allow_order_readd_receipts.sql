-- Extend only the existing receipt kind whitelist; preserve all rows and unique owner/key guards.
ALTER TABLE client_operations
 DROP CHECK ck_client_operations_kind,
 ADD CONSTRAINT ck_client_operations_kind CHECK(kind IN ('CREATE_CATEGORY','CREATE_PRODUCT','CART_ADD','CHECKOUT','ORDER_READD'));
