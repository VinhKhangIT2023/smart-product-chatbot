package thesis.webplatform.catalog.sync;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.*;
import tools.jackson.databind.node.ObjectNode;
import thesis.webplatform.catalog.CatalogSourceReader;

/** P6-A v3 attestation. Java verifies frozen facts and pinned identity; AI owns model bytes. */
public final class CatalogBgeProofVerifier {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Set<String> PIN_FIELDS=Set.of("model","revision","model_files_sha256","code_sha256","config");
    private static final JsonNode PIN=loadPin("/aiu06-reranker-config.json");
    private static final JsonNode SERIAL_PIN=loadPin("/aiu06-serial-reranker-config.json");
    private static final JsonNode PREVIOUS_SERIAL_PIN=loadPin("/aiu06-serial-reranker-previous-demo.json");
    private static final String PREVIOUS_REF="catalog:e998682b-3f42-4e9f-b9a4-741794c4bd0b/2ca14b29-5f7a-4c0a-b6ed-5c19e004b4fd/reranker";
    private static final String PREVIOUS_PROOF="a4ef5e704de089767db1558d92c599f731669c2e1cefc734e21f3be496094370";
    // The dialogue update preserves this already published catalog verbatim.
    // Its prior code identity is accepted only for this exact artifact/proof;
    // newly built catalogs must still match the current source pin.
    private static final JsonNode DIALOGUE_PARENT=loadPin("/aiu06-serial-dialogue-parent.json");
    private static JsonNode loadPin(String resource){
        try(var stream=CatalogBgeProofVerifier.class.getResourceAsStream(resource)){
            if(stream==null)throw new IllegalStateException("Missing BGE pin");
            return JSON.readTree(stream.readAllBytes());
        }catch(java.io.IOException failure){throw new IllegalStateException("Cannot read BGE pin");}
    }
    public static void verifyIdentity(JsonNode identity){
        require(fields(identity).equals(PIN_FIELDS));
        var pin=isSerial(identity)?SERIAL_PIN:PIN;
        for(String name:PIN_FIELDS)require(identity.path(name).equals(pin.path(name)));
    }
    public static boolean isSerial(JsonNode identity){return identity.path("config").path("lifecycle").asString("").equals("serial-process-v1");}
    public static void verifyArtifactIdentity(JsonNode identity,String ref,String proofHash){
        if(PREVIOUS_REF.equals(ref)&&PREVIOUS_PROOF.equals(proofHash)&&PREVIOUS_SERIAL_PIN.equals(identity))return;
        if(DIALOGUE_PARENT.path("ref").asString().equals(ref)
                &&DIALOGUE_PARENT.path("proof_sha256").asString().equals(proofHash)
                &&DIALOGUE_PARENT.path("identity").equals(identity))return;
        verifyIdentity(identity);
    }
    static void verify(CatalogProofVerifier.Expected expected,JsonNode proof,String attempt){
        var base=(ObjectNode)proof.deepCopy();base.remove("reranker");base.remove("base_retrieval_proof_sha256");base.put("proof_schema_version","catalog-proof-v2");
        require(proof.path("base_retrieval_proof_sha256").isString()&&proof.path("base_retrieval_proof_sha256").asString().equals(hash(base)));
        var reranker=proof.path("reranker");var allowed=new HashSet<>(PIN_FIELDS);allowed.addAll(Set.of("ref","full_readback","query"));
        require(fields(reranker).equals(allowed));
        var identity=(ObjectNode)reranker.deepCopy();identity.remove("ref");identity.remove("full_readback");identity.remove("query");
        verifyArtifactIdentity(identity,reranker.path("ref").asString(),hash(proof));
        require(reranker.path("ref").asString().equals("catalog:"+expected.version()+"/"+attempt+"/reranker"));
        require(reranker.path("full_readback").asString().equals("PASS"));
        var query=reranker.path("query");require(fields(query).equals(Set.of("outcome","ids","scores","order")));
        var ids=query.path("ids");var scores=query.path("scores");var order=query.path("order");
        int count=(int)Math.min(5,expected.count());
        require(ids.isArray()&&scores.isArray()&&order.isArray()&&ids.size()==count&&scores.size()==count&&order.size()==count);
        require(query.path("outcome").asString().equals(count==0?"EMPTY":"PASS"));
        var seen=new HashSet<String>();var values=new HashMap<String,BigDecimal>();
        for(int i=0;i<count;i++){
            require(ids.get(i).isString()&&expected.products().contains(ids.get(i).asString())&&seen.add(ids.get(i).asString()));
            var score=scores.get(i);require(score.isString()&&score.asString().length()<=64&&score.asString().matches("[+-]?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]{1,3})?"));
            values.put(ids.get(i).asString(),new BigDecimal(score.asString()));
        }
        var sorted=seen.stream().sorted((a,b)->{int comparison=values.get(b).compareTo(values.get(a));return comparison==0?a.compareTo(b):comparison;}).toList();
        for(int i=0;i<count;i++)require(order.get(i).isString()&&order.get(i).asString().equals(sorted.get(i)));
    }
    public static String hash(JsonNode proof){var out=new StringBuilder();canonicalProof(out,proof);return CatalogSourceReader.sha256(out.toString().getBytes(StandardCharsets.UTF_8));}
    private static void canonicalProof(StringBuilder out,JsonNode node){
        if(node.isObject()){
            out.append('{');var entries=node.properties().stream().sorted(Map.Entry.comparingByKey()).toList();
            for(int i=0;i<entries.size();i++){if(i>0)out.append(',');out.append(JSON.writeValueAsString(entries.get(i).getKey())).append(':');canonicalProof(out,entries.get(i).getValue());}out.append('}');
        }else if(node.isArray()){
            out.append('[');for(int i=0;i<node.size();i++){if(i>0)out.append(',');canonicalProof(out,node.get(i));}out.append(']');
        }else if(node.isString())out.append(JSON.writeValueAsString(node.asString()));
        else if(node.isFloatingPointNumber()){
            // These two closed AIU-03 index diagnostics already exist in v2.
            // Match their Python wire literals exactly without allowing float
            // money or inventing a general cross-language float canonicalizer.
            double value=node.doubleValue();
            if(value==2e-7)out.append("2e-07");
            else if(value==0.999999999999)out.append("0.999999999999");
            else throw new CatalogSyncException("SYNC_BGE_PROOF_INVALID");
        }else{require(node.isNull()||node.isBoolean()||node.isIntegralNumber());out.append(node);}
    }
    private static Set<String> fields(JsonNode node){require(node.isObject());var result=new HashSet<String>();node.properties().forEach(e->result.add(e.getKey()));return result;}
    private static void require(boolean condition){if(!condition)throw new CatalogSyncException("SYNC_BGE_PROOF_INVALID");}
    private CatalogBgeProofVerifier(){}
}
