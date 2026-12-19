package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.CatalogSourceReader;
import static org.assertj.core.api.Assertions.*;

/** Explicit local artifact verification; never connects to SQL or a provider. */
class CatalogProofArtifactTest {
    @Test
    @EnabledIfSystemProperty(named="thesis.test.proof-path",matches=".+")
    void recomputesFullFrozenCatalogAgainstActualPythonProof() throws Exception {
        var json=new ObjectMapper();
        var proof=json.readTree(Files.readAllBytes(Path.of(System.getProperty("thesis.test.proof-path"))));
        var directory=Path.of(System.getProperty("thesis.test.frozen-path"));
        byte[] manifest=Files.readAllBytes(directory.resolve("manifest.json"));
        var builder=new CatalogProofVerifier.Builder(proof.path("version").asString(),proof.path("job_id").asString(),CatalogSourceReader.sha256(manifest),manifest);
        for(int i=0;i<proof.path("chunk_hashes").size();i++)builder.accept(i,Files.readAllBytes(directory.resolve("chunk-%05d.json".formatted(i))));
        var expected=builder.finish();CatalogProofVerifier.verify(expected,proof);
        assertThat(expected.count()).isEqualTo(15714);assertThat(expected.categories()).hasSize(1332);
        assertThat(expected.chunks()).hasSize(37);assertThat(expected.duplicateLeaves()).hasSize(52);
    }
}
