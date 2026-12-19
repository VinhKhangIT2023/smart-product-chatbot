package thesis.webplatform.catalog.sync;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.*;
import tools.jackson.databind.*;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.*;

class CatalogProofVerifierTest {
    private final ObjectMapper json=new ObjectMapper();private JsonNode fixture,proof;
    private CatalogProofVerifier.Expected expected;
    @BeforeEach void load() throws Exception {
        try(var input=getClass().getResourceAsStream("/catalog-proof-python.json")){fixture=json.readTree(input);}
        proof=fixture.path("proof").deepCopy();expected=builder().finish();
    }
    private CatalogProofVerifier.Builder builder(){
        var b=new CatalogProofVerifier.Builder(fixture.path("version").asString(),fixture.path("job").asString(),fixture.path("hash").asString(),fixture.path("manifest").asString().getBytes(StandardCharsets.UTF_8));
        b.accept(0,fixture.path("chunk").asString().getBytes(StandardCharsets.UTF_8));return b;
    }
    private ObjectNode object(String field){return (ObjectNode)proof.path(field);}
    private void rejected(){assertThatThrownBy(()->CatalogProofVerifier.verify(expected,proof)).isInstanceOf(CatalogSyncException.class).hasMessage("SYNC_PROOF_INVALID");}
    @Test void matchesIndependentPythonHashUnicodeEscapingAnd20digitVnd(){CatalogProofVerifier.verify(expected,proof);assertThat(expected.count()).isEqualTo(1);assertThat(expected.fx()).isNull();}
    @Test void rejectsDifferentGenerationJobManifestOrSchema(){
        for(String field:new String[]{"version","job_id","manifest_sha256","schema_version"}){
            proof=fixture.path("proof").deepCopy();((ObjectNode)proof).put(field,"other");rejected();
        }
    }
    @Test void rejectsFalseCountsMissingCoverageAndDifferentChunks(){
        ((ObjectNode)proof).put("unique_id_count",0);rejected();proof=fixture.path("proof").deepCopy();
        ((ObjectNode)proof).putArray("chunk_hashes").add("b".repeat(64));rejected();
    }
    @Test void rejectsWrongModelMetricReferenceCountDimensionOrHash(){
        for(String field:new String[]{"model_version","space","ref","sha256"}){proof=fixture.path("proof").deepCopy();object("product_index").put(field,"other");rejected();}
        for(String field:new String[]{"count","dimension"}){proof=fixture.path("proof").deepCopy();object("product_index").put(field,0);rejected();}
        proof=fixture.path("proof").deepCopy();object("category_index").put("ref","catalog:"+expected.version()+"/1e0d90e3-a530-4be3-a74d-6a53b8817321/categories");rejected();
    }
    @Test void rejectsCatalogPricingTaxonomyTamperAndEligibilityShortcut(){
        for(String field:new String[]{"catalog","pricing","taxonomy"}){proof=fixture.path("proof").deepCopy();object(field).put("sha256","b".repeat(64));rejected();}
        proof=fixture.path("proof").deepCopy();object("pricing").put("eligibility_rechecked_at_query",false);rejected();
        proof=fixture.path("proof").deepCopy();object("pricing").put("fx_snapshot_id","other");rejected();
    }
    @Test void rejectsQueryIdOutsideFrozenCatalogEmptyClaimAndCosineShortcut(){
        ((ObjectNode)proof.path("queries").path("products")).putArray("ids").add("UNKNOWN");rejected();
        proof=fixture.path("proof").deepCopy();((ObjectNode)proof.path("queries").path("products")).put("outcome","EMPTY");rejected();
        proof=fixture.path("proof").deepCopy();((ObjectNode)proof.path("queries").path("categories")).put("cosine_distance_checked",false);rejected();
    }
    @Test void frozenBytesChangedMissingOrOutOfOrderCannotVerify(){
        var b=builder();assertThatThrownBy(()->b.accept(0,fixture.path("chunk").asString().getBytes(StandardCharsets.UTF_8))).isInstanceOf(CatalogSyncException.class);
        assertThatThrownBy(()->new CatalogProofVerifier.Builder(expected.version(),expected.job(),expected.manifestHash(),"{}".getBytes(StandardCharsets.UTF_8))).isInstanceOf(CatalogSyncException.class);
    }
    @Test void emptyComponentRequiresEmptyQueryAndExactEmptyContentHashes(){
        var manifest=(ObjectNode)json.readTree(fixture.path("manifest").asString());
        manifest.put("product_count",0);manifest.putArray("chunks");
        byte[] bytes=json.writeValueAsBytes(manifest);
        expected=new CatalogProofVerifier.Builder(expected.version(),expected.job(),thesis.webplatform.catalog.CatalogSourceReader.sha256(bytes),bytes).finish();
        var root=(ObjectNode)proof;root.put("manifest_sha256",expected.manifestHash());root.put("product_count",0);root.put("unique_id_count",0);root.putArray("chunk_hashes");
        object("product_index").put("count",0);object("catalog").put("sha256",expected.catalogHash());object("pricing").put("sha256",expected.pricingHash());
        var query=(ObjectNode)proof.path("queries").path("products");query.put("outcome","EMPTY");query.putArray("ids");
        CatalogProofVerifier.verify(expected,proof);query.put("outcome","PASS");rejected();
    }
}
