package thesis.webplatform.catalog.sync;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.JsonNode;

@Service
public class CatalogProofReader {
    private final JdbcTemplate jdbc;
    private final String requiredSchema;
    public CatalogProofReader(JdbcTemplate jdbc){this(jdbc,"catalog-proof-v1");}
    @Autowired
    public CatalogProofReader(JdbcTemplate jdbc,@Value("${thesis.catalog.required-proof-schema:catalog-proof-v1}") String requiredSchema){
        if(!java.util.Set.of("catalog-proof-v1","catalog-proof-v2","catalog-proof-v3").contains(requiredSchema))throw new IllegalArgumentException("Unknown proof requirement");
        this.jdbc=jdbc;this.requiredSchema=requiredSchema;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public CatalogProofVerifier.Expected verify(long generation,String version,String job,String hash,JsonNode proof){
        if(requiredSchema.equals("catalog-proof-v2")&&!proof.path("proof_schema_version").asString().equals(requiredSchema))throw new CatalogSyncException("SYNC_PROOF_SCHEMA_REQUIRED");
        if(requiredSchema.equals("catalog-proof-v3")&&!proof.path("proof_schema_version").asString().equals(requiredSchema))throw new CatalogSyncException("SYNC_PROOF_SCHEMA_REQUIRED");
        var expected=expected(generation,version,job,hash);CatalogProofVerifier.verify(expected,proof);return expected;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public CatalogProofVerifier.Expected expected(long generation,String version,String job,String hash){
        var row=jdbc.queryForMap("SELECT m.body,m.sha256,m.job_public_id,g.public_id FROM catalog_manifests m JOIN catalog_generations g ON g.id=m.generation_id WHERE m.generation_id=?",generation);
        if(!version.equals(row.get("public_id"))||!job.equals(row.get("job_public_id"))||!hash.equals(row.get("sha256")))throw new CatalogSyncException("SYNC_PROOF_FROZEN_IDENTITY_MISMATCH");
        var builder=new CatalogProofVerifier.Builder(version,job,hash,(byte[])row.get("body"));
        // Connector/J may buffer an entire result set even with RowCallbackHandler.
        // Fetch one bounded body per query within the same immutable SQL snapshot.
        for(int number:jdbc.queryForList("SELECT number FROM catalog_chunks WHERE generation_id=? ORDER BY number",Integer.class,generation)){
            byte[] body=jdbc.queryForObject("SELECT body FROM catalog_chunks WHERE generation_id=? AND number=?",byte[].class,generation,number);
            builder.accept(number,body);
        }
        return builder.finish();
    }
}
