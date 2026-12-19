package thesis.webplatform.catalog.sync;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.*;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.*;

class CatalogProofV2Test {
    private final ObjectMapper json=new ObjectMapper();
    private record Input(CatalogProofVerifier.Expected expected,JsonNode proof){}
    private Input input() throws Exception {
        var directory=Path.of(System.getProperty("aiu03.fixture"));
        var proof=json.readTree(Files.readAllBytes(directory.resolve("proof.json")));
        var body=Files.readAllBytes(directory.resolve("manifest.json"));
        var b=new CatalogProofVerifier.Builder(proof.path("version").asString(),proof.path("job_id").asString(),proof.path("manifest_sha256").asString(),body);
        b.accept(0,Files.readAllBytes(directory.resolve("chunk-00000.json")));return new Input(b.finish(),proof);
    }
    @Test @EnabledIfSystemProperty(named="aiu03.fixture",matches=".+")
    void verifiesPythonV2FromActualModelAndRejectsEveryRetrievalBindingTamper() throws Exception {
        var in=input();CatalogProofVerifier.verify(in.expected(),in.proof());
        for(String name:new String[]{"ref","catalog_sha256","taxonomy_sha256","id_revision_sha256","model_files_sha256","full_readback"}){
            var p=(ObjectNode)in.proof().deepCopy();((ObjectNode)p.path("retrieval")).put(name,"bad");
            assertThatThrownBy(()->CatalogProofVerifier.verify(in.expected(),p)).isInstanceOf(CatalogSyncException.class);
        }
        for(String name:new String[]{"files","config","code_sha256","query"}){
            var p=(ObjectNode)in.proof().deepCopy();((ObjectNode)p.path("retrieval")).remove(name);
            assertThatThrownBy(()->CatalogProofVerifier.verify(in.expected(),p)).isInstanceOf(CatalogSyncException.class);
        }
        var downgraded=(ObjectNode)in.proof().deepCopy();downgraded.put("proof_schema_version","catalog-proof-v1");
        assertThatThrownBy(()->CatalogProofVerifier.verify(in.expected(),downgraded)).isInstanceOf(CatalogSyncException.class);
        var p=(ObjectNode)in.proof().deepCopy();((ObjectNode)p.path("retrieval").path("files")).remove("lexical.json");
        final var missing=p;assertThatThrownBy(()->CatalogProofVerifier.verify(in.expected(),missing)).isInstanceOf(CatalogSyncException.class);
    }
    @Test void requiredV2ReaderRejectsLegacyBeforeAnySql(){
        var reader=new CatalogProofReader(null,"catalog-proof-v2");
        var proof=json.createObjectNode().put("proof_schema_version","catalog-proof-v1");
        assertThatThrownBy(()->reader.verify(1,"v","j","h",proof)).hasMessage("SYNC_PROOF_SCHEMA_REQUIRED");
    }
}
