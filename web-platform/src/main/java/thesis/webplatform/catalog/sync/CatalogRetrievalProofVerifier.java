package thesis.webplatform.catalog.sync;

import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Authenticated AI full-readback attestation, bound to frozen web contents.
 * Vector/file bytes remain in AI; this does not claim Java re-encoded a model. */
final class CatalogRetrievalProofVerifier {
    private static final JsonNode PIN=pin();
    private static JsonNode pin(){
        try(var stream=CatalogRetrievalProofVerifier.class.getResourceAsStream("/aiu03-retrieval-config.json")){
            if(stream==null)throw new IllegalStateException("Missing retrieval pin");
            return new ObjectMapper().readTree(stream);
        }catch(java.io.IOException e){throw new IllegalStateException("Cannot read retrieval pin");}
    }
    static void verify(CatalogProofVerifier.Expected e,JsonNode proof,String attempt){
        var r=proof.path("retrieval");require(r.isObject());
        require(fields(r).equals(Set.of("ref","count","catalog_sha256","taxonomy_sha256","config","code_sha256",
                "model_files_sha256","files","id_revision_sha256","encoded_vectors","reused_vectors","full_readback","query")));
        require(r.path("ref").asString().equals("catalog:"+e.version()+"/"+attempt+"/compact"));
        require(number(r.path("count"))==e.count());
        equal(r,"catalog_sha256",e.catalogHash());equal(r,"taxonomy_sha256",e.taxonomyHash());equal(r,"id_revision_sha256",e.idRevisionHash());
        for(String name:List.of("config","code_sha256","model_files_sha256"))require(r.path(name).equals(PIN.path(name)));
        hash(proof.path("base_proof_sha256"));
        var files=r.path("files");require(files.isObject()&&fields(files).equals(Set.of("profiles.json","vectors.npy","lexical.json")));
        for(var item:files.properties())hash(item.getValue());
        require(number(r.path("encoded_vectors"))+number(r.path("reused_vectors"))==e.count());
        equal(r,"full_readback","PASS");
        var query=r.path("query");require(query.isObject()&&fields(query).equals(Set.of("outcome","ids")));
        equal(query,"outcome",e.count()==0?"EMPTY":"PASS");
        var ids=query.path("ids");require(ids.isArray()&&ids.size()==Math.min(5,e.count()));
        var seen=new HashSet<String>();for(var id:ids)require(id.isString()&&e.products().contains(id.asString())&&seen.add(id.asString()));
    }
    private static Set<String> fields(JsonNode node){var names=new HashSet<String>();node.properties().forEach(e->names.add(e.getKey()));return names;}
    private static void hash(JsonNode node){require(node.isString()&&node.asString().matches("[a-f0-9]{64}"));}
    private static long number(JsonNode node){require(node.isIntegralNumber()&&node.canConvertToLong()&&node.asLong()>=0);return node.asLong();}
    private static void equal(JsonNode node,String field,String expected){require(node.path(field).isString()&&expected.equals(node.path(field).asString()));}
    private static void require(boolean value){if(!value)throw new CatalogSyncException("SYNC_PROOF_INVALID");}
    private CatalogRetrievalProofVerifier(){}
}
