package thesis.webplatform.catalog.sync;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;

/** All BGE scores are synthetic; this verifies the shared wire contract only. */
class CatalogProofV3Test {
    final ObjectMapper json=new ObjectMapper();JsonNode fixture,proof;CatalogProofVerifier.Expected expected;
    String resource(){return "/aiu06/synthetic-proof-v3.json";}
    @BeforeEach void load()throws Exception{
        try(var stream=getClass().getResourceAsStream(resource())){fixture=json.readTree(stream.readAllBytes());}
        proof=fixture.path("proof").deepCopy();
        var builder=new CatalogProofVerifier.Builder(proof.path("version").asString(),proof.path("job_id").asString(),proof.path("manifest_sha256").asString(),fixture.path("manifest").asString().getBytes(StandardCharsets.UTF_8));
        builder.accept(0,fixture.path("chunk").asString().getBytes(StandardCharsets.UTF_8));expected=builder.finish();
    }
    @Test void verifiesV3WithUnchangedV2BaseAndCanonicalHash(){
        CatalogProofVerifier.verify(expected,proof);assertThat(CatalogBgeProofVerifier.hash(proof)).isEqualTo(fixture.path("proof_sha256").asString());
        var base=proof.deepCopy().asObject();base.remove("reranker");base.remove("base_retrieval_proof_sha256");base.put("proof_schema_version","catalog-proof-v2");
        CatalogProofVerifier.verify(expected,base);assertThat(CatalogBgeProofVerifier.hash(base)).isEqualTo(proof.path("base_retrieval_proof_sha256").asString());
    }
    @Test void rejectsEveryModelCodeConfigRefOrBaseHashTamper(){
        for(String field:List.of("model","revision","model_files_sha256","code_sha256","config","ref","full_readback")){
            var changed=proof.deepCopy();changed.path("reranker").asObject().put(field,"tampered");
            assertThatThrownBy(()->CatalogProofVerifier.verify(expected,changed)).isInstanceOf(CatalogSyncException.class);
        }
        var changed=proof.deepCopy();changed.asObject().put("base_retrieval_proof_sha256","f".repeat(64));
        assertThatThrownBy(()->CatalogProofVerifier.verify(expected,changed)).isInstanceOf(CatalogSyncException.class);
    }
    @Test void rejectsNonfiniteOrNumericScoresMissingOrderAndDuplicateIds(){
        var invalid=new ArrayList<JsonNode>();
        var p=proof.deepCopy();p.path("reranker").path("query").path("scores").asArray().set(0,json.getNodeFactory().stringNode("NaN"));invalid.add(p);
        p=proof.deepCopy();p.path("reranker").path("query").path("scores").asArray().set(0,json.getNodeFactory().numberNode(1.2));invalid.add(p);
        p=proof.deepCopy();p.path("reranker").path("query").asObject().putArray("order");invalid.add(p);
        p=proof.deepCopy();p.path("reranker").path("query").path("ids").asArray().set(0,json.getNodeFactory().stringNode("outside"));invalid.add(p);
        for(var value:invalid)assertThatThrownBy(()->CatalogProofVerifier.verify(expected,value)).isInstanceOf(CatalogSyncException.class);
    }
    @Test void rejectsV3FieldsHiddenUnderOlderSchemaAndV3RequiredDowngrade(){
        for(String schema:List.of("catalog-proof-v1","catalog-proof-v2")){
            var p=proof.deepCopy();p.asObject().put("proof_schema_version",schema);
            assertThatThrownBy(()->CatalogProofVerifier.verify(expected,p)).isInstanceOf(CatalogSyncException.class);
            var reader=new CatalogProofReader(null,"catalog-proof-v3");
            assertThatThrownBy(()->reader.verify(1,"v","j","h",p)).hasMessage("SYNC_PROOF_SCHEMA_REQUIRED");
        }
    }
}
