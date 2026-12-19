package thesis.webplatform.catalog;

import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.CatalogSourceReader.*;

@Service
public class CatalogImportService {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ObjectMapper json;
    public CatalogImportService(JdbcTemplate jdbc,Clock clock,ObjectMapper json) {
        this.jdbc=jdbc; this.clock=clock; this.json=json;
    }
    public record Receipt(String artifactSha256,String generationId,int recordCount,long initialStock,
                          String outcome,String publicationState) {}
    private record Category(long id,Long parent,String path,String name,String source,boolean archived) {}
    @Transactional
    public Receipt importSnapshot(Snapshot source,long initialStock) {
        if (source.products().isEmpty() || initialStock<0) throw new CatalogImportException("INVALID_IMPORT_POLICY",0);
        String state=jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1 FOR UPDATE",String.class);
        if ("SWITCHING".equals(state)) throw new CatalogImportException("PUBLICATION_SWITCH_IN_PROGRESS",0);
        var existing=jdbc.queryForList("SELECT i.*,g.public_id FROM catalog_imports i JOIN catalog_generations g ON g.id=i.generation_id WHERE artifact_sha256=?",source.sha256());
        if (!existing.isEmpty()) {
            var receipt=existing.get(0);
            if (((Number)receipt.get("record_count")).intValue()!=source.products().size()
                    || ((Number)receipt.get("initial_stock_on_hand")).longValue()!=initialStock) {
                throw new CatalogImportException("RECEIPT_POLICY_MISMATCH",0);
            }
            verifyOriginalSnapshot(source,((Number)receipt.get("generation_id")).longValue());
            return new Receipt(source.sha256(),(String)receipt.get("public_id"),source.products().size(),initialStock,"REUSED_WITHOUT_RESET",state);
        }
        var productIds=new HashMap<String,Long>();
        jdbc.query("SELECT id,product_id FROM products",rs->{ productIds.put(rs.getString(2),rs.getLong(1)); });
        for (Product product:source.products()) {
            if (productIds.containsKey(product.productId())) throw new CatalogImportException("PRODUCT_ID_COLLISION",0);
        }
        var categories=new HashMap<String,Category>();
        jdbc.query("SELECT id,parent_id,normalized_path,name,source,path_hash,archived_at IS NOT NULL AS archived FROM categories",rs->{
            categories.put(rs.getString("path_hash"),new Category(rs.getLong("id"),(Long)rs.getObject("parent_id"),
                    rs.getString("normalized_path"),rs.getString("name"),rs.getString("source"),rs.getBoolean("archived")));
        });
        LocalDateTime now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        var leafIds=new HashMap<String,Long>();
        for (Product product:source.products()) {
            leafIds.computeIfAbsent(product.categoryPath(),path->ensureCategory(path,categories,now));
        }
        try {
            jdbc.batchUpdate("INSERT INTO products(product_id,source,source_locator,created_at,updated_at) VALUES (?,'DATASET1',?,?,?)",
                    source.products(),256,(ps,p)->{ ps.setString(1,p.productId()); ps.setString(2,p.sourceLocator());
                        ps.setObject(3,now); ps.setObject(4,now); });
            jdbc.query("SELECT id,product_id FROM products",rs->{ productIds.put(rs.getString(2),rs.getLong(1)); });
            jdbc.batchUpdate("INSERT INTO product_revisions(product_id,revision_no,category_id,title,description,attributes,source_price_usd,pricing_mode,source_artifact_hash,created_at) VALUES (?,1,?,?,?,?,?,'USD_DERIVED',?,?)",
                    source.products(),128,(ps,p)->{ ps.setLong(1,productIds.get(p.productId())); ps.setLong(2,leafIds.get(p.categoryPath()));
                        ps.setString(3,p.title()); ps.setString(4,p.description()); ps.setString(5,p.attributesJson());
                        ps.setBigDecimal(6,p.priceUsd()); ps.setString(7,source.sha256()); ps.setObject(8,now); });
        } catch (DataAccessException e) {
            // MySQL CHECK errors use HY000/3819 and JDBC may not classify them as DataIntegrityViolationException.
            throw new CatalogImportException("DATABASE_INSERT_REJECTED",0);
        }
        var revisions=new HashMap<Long,Long>();
        jdbc.query("SELECT id,product_id FROM product_revisions WHERE source_artifact_hash=? AND revision_no=1",rs->{
            revisions.put(rs.getLong(2),rs.getLong(1));
        },source.sha256());
        String generation=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,state,product_count,schema_version,created_at) VALUES (?,'STAGED',?,'catalog-v1',?)",
                generation,source.products().size(),now);
        long generationId=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,generation);
        jdbc.update("INSERT INTO generation_categories(generation_id,category_id) SELECT ?,id FROM categories WHERE archived_at IS NULL",generationId);
        jdbc.batchUpdate("UPDATE products SET desired_revision_id=? WHERE id=? AND desired_revision_id IS NULL",
                source.products(),256,(ps,p)->{ long id=productIds.get(p.productId()); ps.setLong(1,revisions.get(id)); ps.setLong(2,id); });
        jdbc.batchUpdate("INSERT INTO inventory(product_id,on_hand,reserved,stock_version) VALUES (?,?,0,0)",
                source.products(),256,(ps,p)->{ ps.setLong(1,productIds.get(p.productId())); ps.setLong(2,initialStock); });
        jdbc.batchUpdate("INSERT INTO generation_products(generation_id,product_id,revision_id,sellable) VALUES (?,?,?,FALSE)",
                source.products(),256,(ps,p)->{ long id=productIds.get(p.productId()); ps.setLong(1,generationId); ps.setLong(2,id); ps.setLong(3,revisions.get(id)); });
        var withImages=source.products().stream().filter(p->p.imageUrl()!=null).toList();
        jdbc.batchUpdate("INSERT INTO product_media(revision_id,external_https_url,position) VALUES (?,?,0)",
                withImages,256,(ps,p)->{ ps.setLong(1,revisions.get(productIds.get(p.productId()))); ps.setString(2,p.imageUrl()); });
        jdbc.update("INSERT INTO catalog_imports(artifact_sha256,artifact_name,generation_id,record_count,initial_stock_on_hand,created_at) VALUES (?,?,?,?,?,?)",
                source.sha256(),source.artifactName(),generationId,source.products().size(),initialStock,now);
        return new Receipt(source.sha256(),generation,source.products().size(),initialStock,"CREATED_STAGED",state);
    }
    private long ensureCategory(String path,Map<String,Category> categories,LocalDateTime now) {
        Long parent=null; String cumulative="";
        for (String name:path.split(" > ")) {
            cumulative=cumulative.isEmpty() ? name : cumulative+" > "+name;
            String hash=CatalogSourceReader.sha256(cumulative.getBytes(StandardCharsets.UTF_8));
            var current=categories.get(hash);
            if (current!=null) {
                if (!current.path().equals(cumulative) || !Objects.equals(current.parent(),parent)
                        || current.archived() || !current.name().equals(name) || !current.source().equals("DATASET1")) {
                    throw new CatalogImportException("CATEGORY_COLLISION",0);
                }
                parent=current.id();
            } else {
                String publicId=UUID.randomUUID().toString();
                jdbc.update("INSERT INTO categories(public_id,parent_id,name,normalized_path,path_hash,state,source,created_at,updated_at) VALUES (?,?,?,?,?,'PENDING','DATASET1',?,?)",
                        publicId,parent,name,cumulative,hash,now,now);
                long id=jdbc.queryForObject("SELECT id FROM categories WHERE public_id=?",Long.class,publicId);
                categories.put(hash,new Category(id,parent,cumulative,name,"DATASET1",false)); parent=id;
            }
        }
        return Objects.requireNonNull(parent);
    }
    private void verifyOriginalSnapshot(Snapshot source,long generationId) {
        var expected=new HashMap<String,Product>(); for (var p:source.products()) expected.put(p.productId(),p);
        int[] count={0};
        jdbc.query("SELECT p.product_id,p.source,r.revision_no,r.title,r.description,r.attributes,r.source_price_usd,r.source_artifact_hash FROM generation_products gp JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id WHERE gp.generation_id=?",rs->{
            var product=expected.remove(rs.getString("product_id"));
            if (product==null || !rs.getString("source").equals("DATASET1") || rs.getLong("revision_no")!=1
                    || !source.sha256().equals(rs.getString("source_artifact_hash"))
                    || !product.title().equals(rs.getString("title")) || !Objects.equals(product.description(),rs.getString("description"))
                    || product.priceUsd().compareTo(rs.getBigDecimal("source_price_usd"))!=0
                    || !json.readTree(product.attributesJson()).equals(json.readTree(rs.getString("attributes")))) {
                throw new CatalogImportException("ORIGINAL_SNAPSHOT_MISMATCH",0);
            }
            count[0]++;
        },generationId);
        if (count[0]!=source.products().size() || !expected.isEmpty()) throw new CatalogImportException("INCOMPLETE_RECEIPT",0);
    }
}
