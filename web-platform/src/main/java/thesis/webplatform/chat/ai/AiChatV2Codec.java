package thesis.webplatform.chat.ai;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import static thesis.webplatform.chat.ai.AiChatException.Code.*;

/** Strict internal v2 boundary. Never log these trees or expose trace/binding to a browser. */
public final class AiChatV2Codec {
    public static final Set<String> ACTIONS=Set.of("ASK_HARD_SLOT","ASK_SOFT_SLOT","SEARCH_PRODUCTS","END_SESSION","PRODUCT_DETAILS",
            "CLARIFY_PRODUCT","CLARIFY_CATEGORY","CLARIFY_COLOR","CLARIFY_MATERIAL","CLARIFY_NEED","CATALOG_EXHAUSTED","RETRY");
    public static final Set<String> SLOTS=Set.of("category","size_space","price_range","color","material","style","brand","free_text","product_size_text",
            "retrieval_query","item_role","named_size","excluded_brands","requirements","parent_product","compatible_with");
    public static final Set<String> HARD=Set.of("color","brand","material");
    public static final Set<String> WARNINGS=Set.of("PARTIAL_VERIFICATION","RERANKER_OFF_CPU_CHECKPOINT","GLOBAL_TYPE_AUDIT","NEAR_MATCH",
            "NO_VERIFIED_MATCH","MISSING_CATALOG_FACTS","SCOPED_EXHAUSTED","CONTEXT_CHANGED");
    private static final Set<String> ASPECTS=Set.of("product_type","brand","material","color","size","compatibility","bundle","theme","origin","use_case","feature");
    private static final Set<String> QUOTE_FIELDS=Set.of("title","leaf_category","brand","material","color","colors_json","size_raw","product_dimensions_raw","features","description");
    private static final Set<String> RESULT=Set.of("protocol_version","session_id","outcome","action","reply","slots","hard_constraints","recommended_products","warnings","trace","error_code");
    private static final Set<String> TRACE=Set.of("engine_version","engine_sha256","config_epoch","catalog_version","publication_revision","fx_snapshot_id",
            "artifact_identity","ranking_mode","verifier_status","evidence","dispatches","provider_usage","context_revision","layer");
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();

    public record Expected(String sessionId,String engineVersion,String engineHash,String configEpoch,String catalogVersion,String fxSnapshotId,
                           long aiRevision,JsonNode artifactIdentity,Set<AiChatClient.PricingMode> modes) {
        public Expected {
            if(!uuid(sessionId)||!uuid(catalogVersion)||fxSnapshotId!=null&&!uuid(fxSnapshotId)||engineVersion==null||engineHash==null||!engineHash.matches("[0-9a-f]{64}")
                    ||configEpoch==null||aiRevision<0||artifactIdentity==null||!artifactIdentity.isObject()||modes==null||modes.isEmpty())throw new AiChatException(REQUEST_INVALID);
            artifactIdentity=artifactIdentity.deepCopy();modes=Set.copyOf(modes);
        }
        @Override public JsonNode artifactIdentity(){return artifactIdentity.deepCopy();}
        @Override public String toString(){return "AiV2Expected[redacted]";}
    }
    public record Decoded(JsonNode body) {
        public Decoded {body=body.deepCopy();}
        @Override public JsonNode body(){return body.deepCopy();}
        public String outcome(){return body.path("outcome").asString();}
        @Override public String toString(){return "AiV2Decoded[redacted]";}
    }
    public static JsonNode parse(byte[] body) {
        if(body==null||body.length>AiChatClient.MAX_RESPONSE)throw new AiChatException(RESPONSE_SIZE_INVALID);
        String value;
        try{value=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();}
        catch(CharacterCodingException failure){throw new AiChatException(UTF8_INVALID);}
        try{var node=JSON.readTree(value);safeTree(node,0);return node;}
        catch(AiChatException failure){throw failure;}
        catch(RuntimeException failure){throw new AiChatException(RESPONSE_INVALID);}
    }
    public static Decoded decode(byte[] bytes,int status,Expected expected) {
        var node=parse(bytes);keys(node,RESULT);integer(node.path("protocol_version"),2,2);
        if(!text(node.path("session_id"),36,36).equals(expected.sessionId()))metadata();
        String outcome=text(node.path("outcome"),1,16),action=text(node.path("action"),1,24);
        if(!ACTIONS.contains(action)||!Set.of("SUCCESS","REJECTED","FAILED","UNKNOWN").contains(outcome))invalid();
        if(status!=switch(outcome){case "SUCCESS"->200;case "REJECTED"->503;case "FAILED"->502;default->504;})invalid();
        if(outcome.equals("SUCCESS")) {if(action.equals("RETRY")||!node.path("error_code").isNull())invalid();}
        else if(!action.equals("RETRY")||!text(node.path("error_code"),1,80).matches("[A-Za-z0-9_]+")||!node.path("recommended_products").isArray()||!node.path("recommended_products").isEmpty())invalid();
        text(node.path("reply"),1,12000);
        slots(node.path("slots"));strings(node.path("hard_constraints"),HARD,3,true);
        strings(node.path("warnings"),WARNINGS,8,true);
        var trace=node.path("trace");keys(trace,TRACE);
        artifact(trace.path("artifact_identity"));
        if(JSON.writeValueAsBytes(trace).length>65536)invalid();
        if(!text(trace.path("engine_version"),1,128).equals(expected.engineVersion())||!text(trace.path("engine_sha256"),64,64).equals(expected.engineHash())
                ||!text(trace.path("config_epoch"),1,128).equals(expected.configEpoch())||!text(trace.path("catalog_version"),36,36).equals(expected.catalogVersion())
                ||integer(trace.path("publication_revision"),0,Long.MAX_VALUE)!=expected.aiRevision()||!Objects.equals(nullable(trace.path("fx_snapshot_id"),36),expected.fxSnapshotId())
                ||!trace.path("artifact_identity").equals(expected.artifactIdentity()))metadata();
        if(!Set.of("not_run","hybrid_rrf","hybrid_bge").contains(text(trace.path("ranking_mode"),1,32))
                ||!Set.of("NOT_RUN","COMPLETE","PARTIAL").contains(text(trace.path("verifier_status"),1,16))
                ||!Set.of("GUARDED_PROVIDER","SYNTHETIC_PROVIDER_CPU_CHECKPOINT","SYNTHETIC_PROVIDER_BGE").contains(text(trace.path("layer"),1,64)))invalid();
        boolean bge=trace.path("artifact_identity").has("reranker");
        if(bge){
            boolean serial=thesis.webplatform.catalog.sync.CatalogBgeProofVerifier.isSerial(trace.path("artifact_identity").path("reranker"));
            if(!trace.path("engine_version").asString().equals(serial?"aiu06-bge-serial-v1":"aiu06-bge-v1")||!Set.of("GUARDED_PROVIDER","SYNTHETIC_PROVIDER_BGE").contains(trace.path("layer").asString())||trace.path("ranking_mode").asString().equals("hybrid_rrf"))metadata();
        }
        else if(trace.path("ranking_mode").asString().equals("hybrid_bge")||trace.path("layer").asString().equals("SYNTHETIC_PROVIDER_BGE"))metadata();
        long dispatched=integer(trace.path("dispatches"),0,2);integer(trace.path("context_revision"),0,Long.MAX_VALUE);
        if(outcome.equals("REJECTED")&&dispatched!=0||outcome.equals("FAILED")&&dispatched==0)invalid();
        usage(trace.path("provider_usage"));
        if(trace.path("provider_usage").size()>dispatched)invalid();
        var audit=trace.path("evidence");array(audit,12);var audited=new HashMap<String,JsonNode>();
        for(var item:audit){keys(item,Set.of("product_id","status","evidence","missing"));String id=product(item.path("product_id"));
            if(audited.put(id,item)!=null||!Set.of("exact","suitable","uncertain","conflict").contains(text(item.path("status"),1,16)))invalid();
            quotes(item.path("evidence"),false);stringArray(item.path("missing"),12,200);}
        var cards=node.path("recommended_products");array(cards,5);var ids=new HashSet<String>();
        if(!outcome.equals("SUCCESS")&&!cards.isEmpty())invalid();
        for(var card:cards){
            var allowed=new HashSet<>(Set.of("product_id","content_revision","catalog_version","fx_snapshot_id","source_price_usd","effective_price_vnd","pricing_mode","title","brand","material","color","match_type","evidence"));
            var actual=names(card);if(actual.contains("relaxed_constraint"))allowed.add("relaxed_constraint");keys(card,allowed);
            String id=product(card.path("product_id"));if(!ids.add(id))invalid();integer(card.path("content_revision"),1,Long.MAX_VALUE);
            if(!text(card.path("catalog_version"),36,36).equals(expected.catalogVersion()))metadata();
            String mode=text(card.path("pricing_mode"),1,16),match=text(card.path("match_type"),1,16);
            if(!Set.of("hard_match","near").contains(match)||expected.modes().stream().noneMatch(m->m.name().equals(mode)))invalid();
            // VND is exact integer money, never a floating-point estimate or a browser purchase authority.
            if(!card.path("effective_price_vnd").isIntegralNumber()||card.path("effective_price_vnd").bigIntegerValue().signum()<=0||card.path("effective_price_vnd").bigIntegerValue().toString().length()>20)invalid();
            text(card.path("title"),1,20000);for(String field:List.of("brand","material","color"))nullable(card.path(field),20000);
            if(mode.equals("FIXED_VND")){if(!card.path("fx_snapshot_id").isNull())invalid();if(!card.path("source_price_usd").isNull())decimal(card.path("source_price_usd"));}
            else {if(expected.fxSnapshotId()==null||!expected.fxSnapshotId().equals(text(card.path("fx_snapshot_id"),36,36)))metadata();decimal(card.path("source_price_usd"));}
            if(match.equals("near")){if(!Set.of("price_range","brand","color","material").contains(text(card.path("relaxed_constraint"),1,32)))invalid();}
            else if(card.has("relaxed_constraint"))invalid();
            boolean details=action.equals("PRODUCT_DETAILS");quotes(card.path("evidence"),details);
            if(!details){var check=audited.get(id);if(check==null||!Set.of("exact","suitable").contains(check.path("status").asString())||!check.path("missing").isEmpty()||!check.path("evidence").equals(card.path("evidence")))invalid();}
        }
        return new Decoded(node);
    }
    private static void slots(JsonNode slots){
        keys(slots,SLOTS);
        for(var entry:slots.properties()){
            var value=entry.getValue();if(value.isNull())continue;
            if(entry.getKey().equals("requirements")){
                array(value,24);for(var row:value){keys(row,Set.of("aspect","value","polarity","required","source"));
                    if(!ASPECTS.contains(text(row.path("aspect"),1,32))||!Set.of("include","exclude").contains(text(row.path("polarity"),1,8))||!row.path("required").isBoolean())invalid();
                    text(row.path("value"),1,400);text(row.path("source"),1,400);}
            }else if(entry.getKey().equals("excluded_brands"))stringArray(value,20,100);
            else {String v=text(value,1,1000);if(entry.getKey().equals("item_role")&&!Set.of("primary","accessory","any").contains(v))invalid();}
        }
    }
    private static void usage(JsonNode usage){array(usage,2);var phases=new HashSet<String>();
        for(var call:usage){keys(call,Set.of("phase","model","endpoint","prompt_tokens","completion_tokens","actual_cost_usd","state","generation_id","provider_http_decode_ms","max_tokens"));
            String phase=text(call.path("phase"),1,16);if(!Set.of("extraction","verifier").contains(phase)||!phases.add(phase))invalid();int ceiling=phase.equals("extraction")?1800:3200;
            if(!text(call.path("model"),1,128).equals("qwen/qwen3.8-27b")||!text(call.path("endpoint"),1,128).equals("chutes/fp8")||!text(call.path("state"),1,16).equals("COMPLETED"))invalid();
            integer(call.path("prompt_tokens"),0,262144);integer(call.path("completion_tokens"),0,ceiling);integer(call.path("max_tokens"),ceiling,ceiling);decimal(call.path("actual_cost_usd"));
            String generation=nullable(call.path("generation_id"),128);if(generation!=null&&!generation.matches("[A-Za-z0-9_-]{1,128}"))invalid();
            var timing=call.path("provider_http_decode_ms");if(!timing.isNumber()||!Double.isFinite(timing.doubleValue())||timing.doubleValue()<0||timing.doubleValue()>95000)invalid();
        }
    }
    public static void artifact(JsonNode identity){
        boolean bge=identity.has("reranker");var fields=new HashSet<>(Set.of("artifact_ref","proof_sha256","retrieval_config","retrieval_code","model_files"));
        if(bge)fields.addAll(Set.of("base_retrieval_proof_sha256","reranker"));keys(identity,fields);
        if(!text(identity.path("artifact_ref"),1,200).matches("catalog:[0-9a-f-]{36}/[0-9a-f-]{36}/"+(bge?"reranker":"compact"))
                ||!text(identity.path("proof_sha256"),64,64).matches("[0-9a-f]{64}")||!text(identity.path("model_files"),64,64).matches("[0-9a-f]{64}"))invalid();
        JsonNode pins;try(var stream=AiChatV2Codec.class.getResourceAsStream("/aiu03-retrieval-config.json")){pins=JSON.readTree(stream.readAllBytes());}catch(java.io.IOException failure){throw new AiChatException(CONFIG_INVALID);}
        if(!identity.path("retrieval_config").equals(pins.path("config"))||!identity.path("retrieval_code").equals(pins.path("code_sha256"))||!identity.path("model_files").equals(pins.path("model_files_sha256")))metadata();
        if(bge){
            if(!text(identity.path("base_retrieval_proof_sha256"),64,64).matches("[0-9a-f]{64}"))invalid();
            try{thesis.webplatform.catalog.sync.CatalogBgeProofVerifier.verifyArtifactIdentity(identity.path("reranker"),
                    identity.path("artifact_ref").asString(),identity.path("proof_sha256").asString());}
            catch(thesis.webplatform.catalog.sync.CatalogSyncException failure){metadata();}
        }
    }
    private static void quotes(JsonNode node,boolean empty){array(node,8);if(!empty&&node.isEmpty())invalid();
        for(var quote:node){keys(quote,Set.of("field","quote"));if(!QUOTE_FIELDS.contains(text(quote.path("field"),1,32)))invalid();text(quote.path("quote"),1,500);}}
    private static String product(JsonNode node){String value=text(node,1,64);if(!value.matches("[A-Za-z0-9_-]+"))invalid();return value;}
    private static void decimal(JsonNode node){String value=text(node,1,80);if(!value.matches("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]{1,3})?")||new BigDecimal(value).signum()<0)invalid();}
    private static void stringArray(JsonNode node,int max,int length){array(node,max);for(var item:node)text(item,1,length);}
    private static void strings(JsonNode node,Set<String> allow,int max,boolean unique){array(node,max);var seen=new HashSet<String>();for(var item:node){String value=text(item,1,64);if(!allow.contains(value)||unique&&!seen.add(value))invalid();}}
    private static void array(JsonNode node,int max){if(!node.isArray()||node.size()>max)invalid();}
    public static Set<String> names(JsonNode node){if(!node.isObject())invalid();var keys=new HashSet<String>();for(var entry:node.properties())keys.add(entry.getKey());return keys;}
    public static void keys(JsonNode node,Set<String> keys){if(!names(node).equals(keys))invalid();}
    public static long integer(JsonNode node,long min,long max){if(!node.isIntegralNumber()||!node.canConvertToLong()||node.longValue()<min||node.longValue()>max)invalid();return node.longValue();}
    public static String text(JsonNode node,int min,int max){if(!node.isString())invalid();String value=node.asString();int count=value.codePointCount(0,value.length());if(count<min||count>max||min>0&&value.isBlank())invalid();return value;}
    private static String nullable(JsonNode node,int max){if(node.isNull())return null;return text(node,1,max);}
    public static boolean uuid(String value){try{return value!=null&&UUID.fromString(value).toString().equals(value);}catch(IllegalArgumentException failure){return false;}}
    private static void safeTree(JsonNode node,int depth){if(node==null||depth>32)invalid();
        if(node.isString()){String value=text(node,0,20000);for(int i=0;i<value.length();i++){char c=value.charAt(i);if(c==0||Character.isLowSurrogate(c))invalid();if(Character.isHighSurrogate(c)&&(++i>=value.length()||!Character.isLowSurrogate(value.charAt(i))))invalid();}}
        else if(node.isObject())for(var entry:node.properties()){if(entry.getKey().length()>200)invalid();safeTree(entry.getValue(),depth+1);}
        else if(node.isArray())for(var item:node)safeTree(item,depth+1);
        else if(node.isNumber()&&!Double.isFinite(node.doubleValue()))invalid();
    }
    private static void invalid(){throw new AiChatException(RESPONSE_INVALID);}
    private static void metadata(){throw new AiChatException(METADATA_MISMATCH);}
}
