package thesis.webplatform.catalog.sync;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Reuse the full attestation tamper checks for the explicit serial pins. */
class CatalogSerialProofTest extends CatalogProofV3Test {
    @Override String resource(){return "/aiu06/synthetic-proof-v3-serial.json";}

    @Test void previousDemoIdentityRequiresExactArtifactAndProof() throws Exception {
        try (var file = getClass().getResourceAsStream("/aiu06-serial-reranker-previous-demo.json")) {
            var identity = new ObjectMapper().readTree(file);
            var ref = "catalog:e998682b-3f42-4e9f-b9a4-741794c4bd0b/2ca14b29-5f7a-4c0a-b6ed-5c19e004b4fd/reranker";
            var proof = "a4ef5e704de089767db1558d92c599f731669c2e1cefc734e21f3be496094370";
            CatalogBgeProofVerifier.verifyArtifactIdentity(identity, ref, proof);
            assertThrows(CatalogSyncException.class,
                    () -> CatalogBgeProofVerifier.verifyArtifactIdentity(identity, ref, "0".repeat(64)));
            assertThrows(CatalogSyncException.class,
                    () -> CatalogBgeProofVerifier.verifyArtifactIdentity(identity, ref + "-other", proof));
        }
    }

    @Test void dialogueParentRequiresExactIdentityArtifactAndProof() throws Exception {
        try (var file = getClass().getResourceAsStream("/aiu06-serial-dialogue-parent.json")) {
            var parent = new ObjectMapper().readTree(file);
            var identity = parent.path("identity");
            var ref = parent.path("ref").asString();
            var proof = parent.path("proof_sha256").asString();
            CatalogBgeProofVerifier.verifyArtifactIdentity(identity, ref, proof);
            assertThrows(CatalogSyncException.class,
                    () -> CatalogBgeProofVerifier.verifyIdentity(identity));
            assertThrows(CatalogSyncException.class,
                    () -> CatalogBgeProofVerifier.verifyArtifactIdentity(identity, ref, "0".repeat(64)));
            assertThrows(CatalogSyncException.class,
                    () -> CatalogBgeProofVerifier.verifyArtifactIdentity(identity, ref + "-other", proof));
            var tampered = identity.deepCopy();
            ((tools.jackson.databind.node.ObjectNode) tampered).put("revision", "unverified");
            assertThrows(CatalogSyncException.class,
                    () -> CatalogBgeProofVerifier.verifyArtifactIdentity(tampered, ref, proof));
        }
    }
}
