package thesis.webplatform.catalog.admin;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.account.AccountPrincipal;
import static thesis.webplatform.catalog.admin.CatalogAdminAuthorization.*;

@Service
public class CatalogArchiveService {
    private final JdbcTemplate jdbc;
    private final CatalogGenerationWriter generations;
    private final Clock clock;

    public CatalogArchiveService(JdbcTemplate jdbc, CatalogGenerationWriter generations, Clock clock) {
        this.jdbc = jdbc;
        this.generations = generations;
        this.clock = clock;
    }

    private record Item(long id, long version, boolean archived) {}

    @Transactional
    public void product(AccountPrincipal actor, String productId, long expectedRevision) {
        if (productId == null || !productId.matches("[A-Za-z0-9_-]{1,64}") || expectedRevision < 1)
            throw CatalogAdminReadService.invalid();
        generations.lock();
        require(jdbc, actor);
        var item = find("""
                SELECT p.id,r.revision_no,p.archived_at IS NOT NULL
                FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id
                WHERE p.product_id=? FOR UPDATE
                """, productId);
        if (item.archived()) return;
        if (item.version() != expectedRevision)
            throw error(409, "PRODUCT_REVISION_CONFLICT", "Sản phẩm đã thay đổi. Vui lòng tải lại và kiểm tra trước khi tiếp tục.");
        generations.requireStable();
        var now = now();
        jdbc.update("UPDATE products SET archived_at=?,immediate_disabled=TRUE,updated_at=? WHERE id=?", now, now, item.id());
        replacePending("generation_products", "product_id", item.id(), now);
        generations.enqueue();
        audit(actor, item.id(), null, "ARCHIVE_PRODUCT", now);
    }

    @Transactional
    public void category(AccountPrincipal actor, String categoryId) {
        uuid(categoryId);
        generations.lock();
        require(jdbc, actor);
        var item = find("SELECT id,row_version,archived_at IS NOT NULL FROM categories WHERE public_id=? FOR UPDATE", categoryId);
        if (item.archived()) return;
        generations.requireStable();
        long products = jdbc.queryForObject("""
                SELECT COUNT(*) FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id
                WHERE p.archived_at IS NULL AND r.category_id=?
                """, Long.class, item.id());
        long children = jdbc.queryForObject("SELECT COUNT(*) FROM categories WHERE parent_id=? AND archived_at IS NULL", Long.class, item.id());
        if (products > 0 || children > 0)
            throw error(409, "CATEGORY_IN_USE", "Danh mục còn " + products + " sản phẩm và " + children
                    + " danh mục con đang sử dụng. Hãy chuyển hoặc xóa các mục này trước.");
        var now = now();
        jdbc.update("UPDATE categories SET archived_at=?,updated_at=? WHERE id=?", now, now, item.id());
        replacePending("generation_categories", "category_id", item.id(), now);
        generations.enqueue();
        audit(actor, null, item.id(), "ARCHIVE_CATEGORY", now);
    }

    private Item find(String query, String publicId) {
        List<Item> rows = jdbc.query(query, (r, n) -> new Item(r.getLong(1), r.getLong(2), r.getBoolean(3)), publicId);
        if (rows.isEmpty()) throw error(404, "CATALOG_ITEM_NOT_FOUND", "Không tìm thấy mục trong catalog.");
        return rows.get(0);
    }

    // Keep the unaffected FIFO prefix. Descendants of a superseded job also need a new parent.
    // The publication lock fences new activation claims. A sync response using an old lease is ignored.
    private void replacePending(String mapping, String member, long id, LocalDateTime now) {
        Long first = jdbc.queryForObject("""
                SELECT MIN(j.id) FROM catalog_sync_jobs j
                JOIN %s m ON m.generation_id=j.generation_id
                WHERE j.state NOT IN ('DONE','SUPERSEDED') AND m.%s=?
                """.formatted(mapping, member), Long.class, id);
        if (first != null) {
            var ids = jdbc.queryForList("""
                    SELECT id FROM catalog_sync_jobs
                    WHERE id>=? AND state NOT IN ('DONE','SUPERSEDED') AND activation_requested=TRUE
                    FOR UPDATE
                    """, Long.class, first);
            if (!ids.isEmpty())
                throw error(409, "CATALOG_PUBLICATION_BUSY", "Catalog đang xác minh một lần công bố. Vui lòng thử lại sau.");
            jdbc.update("""
                    UPDATE catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id
                    SET j.state='SUPERSEDED',j.error_code='SYNC_CATALOG_ARCHIVED',j.revision=j.revision+1,
                        j.lease_owner=NULL,j.lease_until=NULL,j.next_attempt_at=NULL,j.updated_at=?,g.state='FAILED'
                    WHERE j.id>=? AND j.state NOT IN ('DONE','SUPERSEDED')
                    """, now, first);
        }
        // A price snapshot can be staged before the worker creates its sync job.
        jdbc.update("""
                UPDATE catalog_generations g JOIN %s m ON m.generation_id=g.id
                LEFT JOIN catalog_sync_jobs j ON j.generation_id=g.id
                SET g.state='FAILED' WHERE g.state='STAGED' AND j.id IS NULL AND m.%s=?
                """.formatted(mapping, member), id);
    }

    private void audit(AccountPrincipal actor, Long product, Long category, String action, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO catalog_admin_audit
                    (actor_id,target_product_id,target_category_id,action,before_safe,after_safe,occurred_at,request_id)
                VALUES (?,?,?,?,'{"archived":false}','{"archived":true}',?,?)
                """, actor.id(), product, category, action, now, java.util.UUID.randomUUID().toString());
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
