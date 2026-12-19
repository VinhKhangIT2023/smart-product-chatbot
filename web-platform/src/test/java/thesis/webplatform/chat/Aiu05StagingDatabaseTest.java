package thesis.webplatform.chat;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;
import thesis.webplatform.catalog.*;
import thesis.webplatform.catalog.sync.*;
import thesis.webplatform.chat.ai.*;
import thesis.webplatform.config.MySqlTargetGuard;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.*;
import static org.assertj.core.api.Assertions.*;

/** Exact approved staging only. Synthetic retained history; no cleanup/reset or Spring workers. */
@EnabledIfSystemProperty(named="aiu05.staging",matches="true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Aiu05StagingDatabaseTest {
    static final String URL="jdbc:mysql://localhost:3306/thesis_web_aiu_staging?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    static DriverManagerDataSource source(String role){var ds=new DriverManagerDataSource(URL,"thesis_web_aiu_staging_"+role,System.getenv("AIU05_WEB_"+role.toUpperCase(Locale.ROOT)+"_PASSWORD"));return ds;}
    @Configuration(proxyBeanMethods=false) @EnableTransactionManagement static class Config {
        @Bean DriverManagerDataSource dataSource(){return source("app");}
        @Bean JdbcTemplate jdbc(DriverManagerDataSource ds){return new JdbcTemplate(ds);}
        @Bean JdbcTransactionManager transactionManager(DriverManagerDataSource ds){return new JdbcTransactionManager(ds);}
        @Bean ObjectMapper json(){return new ObjectMapper();}
        @Bean Clock clock(){return Clock.systemUTC();}
        @Bean ChatDemoPolicy demo(Clock clock){return ChatDemoPolicy.disabled(clock);}
        @Bean ChatUsagePolicy usage(Clock clock){return ChatUsagePolicy.disabled(clock);}
        @Bean CartService cart(JdbcTemplate jdbc,CatalogReadService catalog,ObjectMapper json,Clock clock){return new CartService(jdbc,catalog,json,clock);}
    }
    AnnotationConfigApplicationContext context;JdbcTemplate jdbc;ObjectMapper json;TransactionTemplate tx;
    ConversationService conversations;ChatTurnService turns;ChatV2TurnService v2;ChatReadService reads;
    JsonNode search;String legacyConversation,legacyClient;Map<String,Object> receipt=new LinkedHashMap<>();
    Map<String,Object> businessBefore;
    @BeforeAll void prepareAndMigrateOnlyExactStaging()throws Exception{
        var migration=source("migrator");MySqlTargetGuard.checkStagingUrl(URL);
        try(var connection=migration.getConnection()){MySqlTargetGuard.checkStagingConnection(connection,"c274c987-6628-11f1-986f-005056c00001");}
        context=new AnnotationConfigApplicationContext();context.register(Config.class,ConversationService.class,ChatTurnService.class,ChatCompletionService.class,
                ChatV2TurnService.class,ChatReadService.class,CatalogReadService.class,CatalogProofReader.class,ProductFeedbackService.class);context.refresh();
        jdbc=context.getBean(JdbcTemplate.class);json=context.getBean(ObjectMapper.class);tx=new TransactionTemplate(context.getBean(JdbcTransactionManager.class));
        businessBefore=businessSnapshot();
        var flyway=Flyway.configure().dataSource(migration).locations("classpath:db/migration").target("19").cleanDisabled(true).baselineOnMigrate(false).load();
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_aiu_staging");
        int before=jdbc.queryForObject("SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1",Integer.class);
        if(Boolean.getBoolean("aiu06.no-migration")&&before!=19)throw new IllegalStateException("AIU06_REQUIRES_EXISTING_V19_NO_MIGRATION");
        if(before==18){
            // Representative old row is committed before DDL and kept afterwards.
            legacyConversation=UUID.randomUUID().toString();legacyClient=UUID.randomUUID().toString();
            tx.executeWithoutResult(s->{
                jdbc.update("INSERT INTO conversations(public_id,guest_session_hash,state,created_at,updated_at) VALUES(?,?,'CONTEXT_LOST',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",legacyConversation,"5".repeat(64));
                long c=jdbc.queryForObject("SELECT id FROM conversations WHERE public_id=?",Long.class,legacyConversation);
                long g=jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class);
                jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,reply_safe,status,binding_revision,requested_generation_id,returned_generation_id,allowed_pricing_modes,returned_ai_session_id,action,slots_json,received_at,completed_at) VALUES(?,?,1,?,'SYNTHETIC AIU05 LEGACY','0000000000000000000000000000000000000000000000000000000000000000','Lịch sử tổng hợp trước V19','COMPLETED',0,?,?,JSON_ARRAY('FIXED_VND'),'legacy-synthetic-context','SEARCH_PRODUCTS',JSON_OBJECT('category','synthetic'),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",c,legacyClient,UUID.randomUUID().toString(),g,g);
            });
            String old=jdbc.queryForObject("SELECT CAST(slots_json AS CHAR) FROM chat_turns WHERE client_turn_id=?",String.class,legacyClient);
            flyway.migrate();assertThat(jdbc.queryForObject("SELECT CAST(slots_json AS CHAR) FROM chat_turns WHERE client_turn_id=?",String.class,legacyClient)).isEqualTo(old);
            assertThat(jdbc.queryForObject("SELECT protocol_version FROM chat_turns WHERE client_turn_id=?",Integer.class,legacyClient)).isNull();
        }else{assertThat(before).isEqualTo(19);flyway.validate();
            var old=jdbc.queryForList("SELECT c.public_id,t.client_turn_id FROM conversations c JOIN chat_turns t ON t.conversation_id=c.id WHERE c.guest_session_hash=? AND t.input_message='SYNTHETIC AIU05 LEGACY' ORDER BY t.id LIMIT 1","5".repeat(64));
            assertThat(old).hasSize(1);legacyConversation=(String)old.get(0).get("public_id");legacyClient=(String)old.get(0).get("client_turn_id");}
        assertThat(flyway.info().pending()).isEmpty();receipt.put("schema","V19_STAGING_ONLY");receipt.put("from",before);
        conversations=context.getBean(ConversationService.class);turns=context.getBean(ChatTurnService.class);v2=context.getBean(ChatV2TurnService.class);reads=context.getBean(ChatReadService.class);
        try(var stream=getClass().getResourceAsStream("/aiu05/closing-search-synthetic.json")){search=json.readTree(stream.readAllBytes());}
        if(Boolean.getBoolean("aiu06.no-migration"))alignFixtureWithCurrentPublication();
    }
    void alignFixtureWithCurrentPublication(){
        // AIU06 has published a different, full generation. Bind this fixture
        // to its real proof; never rewrite SQL proof/pointers to fit old data.
        var current=jdbc.queryForMap("SELECT g.public_id,g.proof_json,f.public_id AS fx_id FROM publication_control pc JOIN catalog_generations g ON g.id=pc.active_generation_id LEFT JOIN fx_snapshots f ON f.id=g.fx_snapshot_id WHERE pc.id=1");
        var proof=json.readTree((String)current.get("proof_json"));boolean bge=proof.path("proof_schema_version").asString().equals("catalog-proof-v3");
        var retrieval=proof.path("retrieval");var identity=json.createObjectNode().put("artifact_ref",(bge?proof.path("reranker"):retrieval).path("ref").asString()).put("proof_sha256",CatalogBgeProofVerifier.hash(proof));
        identity.set("retrieval_config",retrieval.path("config"));identity.set("retrieval_code",retrieval.path("code_sha256"));identity.set("model_files",retrieval.path("model_files_sha256"));
        if(bge){identity.set("base_retrieval_proof_sha256",proof.path("base_retrieval_proof_sha256"));var reranker=identity.putObject("reranker");for(String field:List.of("model","revision","model_files_sha256","code_sha256","config"))reranker.set(field,proof.path("reranker").path(field));}
        var trace=search.path("trace").asObject();trace.put("catalog_version",(String)current.get("public_id")).put("fx_snapshot_id",(String)current.get("fx_id"));trace.set("artifact_identity",identity);
        if(bge){trace.put("engine_version","aiu06-bge-v1").put("ranking_mode","hybrid_bge").put("layer","SYNTHETIC_PROVIDER_BGE");search.asObject().putArray("warnings");}
        for(var card:search.path("recommended_products")){card.asObject().put("catalog_version",(String)current.get("public_id"));if(card.path("pricing_mode").asString().equals("USD_DERIVED"))card.asObject().put("fx_snapshot_id",(String)current.get("fx_id"));}
    }
    ChatOwner owner(){return new ChatOwner(null,CatalogSourceReader.sha256(UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII)));}
    Map<String,Object> businessSnapshot(){
        var snapshot=new LinkedHashMap<String,Object>();
        for(String table:List.of("accounts","carts","orders","payment_attempts","stock_movements")){
            var rows=jdbc.query("SELECT * FROM "+table+" ORDER BY id",(rs,index)->{var values=new ArrayList<String>();for(int col=1;col<=rs.getMetaData().getColumnCount();col++)values.add(rs.getString(col));return values;});
            snapshot.put(table,Map.of("rows",rows.size(),"sha256",CatalogSourceReader.sha256(json.writeValueAsBytes(rows))));
        }
        return snapshot;
    }
    AiChatV2Client.Prepared prepared(){
        var t=search.path("trace");var cap=json.createObjectNode().put("engine_epoch","fixture-engine").put("engine_sha256",t.path("engine_sha256").asString()).put("engine_version",t.path("engine_version").asString())
                .put("config_epoch",t.path("config_epoch").asString()).put("catalog_version",t.path("catalog_version").asString()).put("ai_revision",t.path("publication_revision").asLong())
                .put("provider_mode","SYNTHETIC_NO_PAID_GRANT").put("bge",t.path("artifact_identity").has("reranker")?"BGE_V2_M3_CPU_FP32":"OFF_CPU_CHECKPOINT");
        cap.set("fx_snapshot_id",t.path("fx_snapshot_id"));cap.set("artifact_identity",t.path("artifact_identity"));cap.putArray("allowed_pricing_modes").add("FIXED_VND");return new AiChatV2Client.Prepared(cap,System.nanoTime()+TimeUnit.SECONDS.toNanos(95));
    }
    ChatV2TurnService.Claim claim(ChatOwner owner){String conversation=conversations.create(owner).conversation_id();return v2.claim(owner,conversation,new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC AIU05 REQUEST"),prepared()).claim();}
    AiChatV2Codec.Decoded decoded(ChatV2TurnService.Claim claim,String sid,String outcome){var body=search.deepCopy();body.asObject().put("session_id",sid).put("outcome",outcome);
        if(!outcome.equals("SUCCESS"))body.asObject().put("action","RETRY").put("error_code","SYNTHETIC_VERIFIER_FAILED").putArray("recommended_products");
        if(outcome.equals("REJECTED"))body.path("trace").asObject().put("dispatches",0).putArray("provider_usage");
        var t=body.path("trace");return AiChatV2Codec.decode(json.writeValueAsBytes(body),switch(outcome){case "SUCCESS"->200;case "REJECTED"->503;case "FAILED"->502;default->504;},
                new AiChatV2Codec.Expected(sid,t.path("engine_version").asString(),t.path("engine_sha256").asString(),t.path("config_epoch").asString(),t.path("catalog_version").asString(),t.path("fx_snapshot_id").asString(),t.path("publication_revision").asLong(),t.path("artifact_identity"),claim.turn().allowedModes()));}
    @Test @Order(1) void legacyReaderKeepsUnknownVersionAndNewConstraintsRejectInvalidStates(){
        if(legacyConversation!=null){var turn=reads.read(new ChatOwner(null,"5".repeat(64)),legacyConversation,legacyClient);assertThat(turn.result().protocol_version()).isNull();assertThat(turn.result().reply()).isEqualTo("Lịch sử tổng hợp trước V19");}
        var prior=jdbc.queryForList("SELECT c.public_id,c.guest_session_hash,t.client_turn_id FROM conversations c JOIN chat_turns t ON t.conversation_id=c.id WHERE t.protocol_version=2 AND t.status='COMPLETED' AND c.guest_session_hash IS NOT NULL ORDER BY t.id LIMIT 1");
        if(!prior.isEmpty()){var row=prior.get(0);assertThat(reads.read(new ChatOwner(null,(String)row.get("guest_session_hash")),(String)row.get("public_id"),(String)row.get("client_turn_id")).result().protocol_version()).isEqualTo(2);receipt.put("previous_jvm_v2_read",true);}
        tx.executeWithoutResult(s->{var c=claim(owner());assertThatThrownBy(()->jdbc.update("UPDATE chat_turns SET status='INVALID',lease_until=NULL,completed_at=UTC_TIMESTAMP(6) WHERE id=?",c.turn().turnId()))
            .isInstanceOfSatisfying(org.springframework.jdbc.UncategorizedSQLException.class,e->{assertThat(e.getSQLException().getErrorCode()).isEqualTo(3819);assertThat(e.getSQLException().getMessage()).contains("ck_turn_aiu05_status");});s.setRollbackOnly();});
    }
    @Test @Order(2) void sidIsDurableBeforeDispatchAndHistoryUsesStoredSnapshots(){
        var owner=owner();var c=claim(owner);String sid=UUID.randomUUID().toString();assertThat(v2.bindSession(c,sid)).isTrue();
        assertThat(jdbc.queryForObject("SELECT sent_ai_session_id FROM chat_turns WHERE id=?",String.class,c.turn().turnId())).isEqualTo(sid);
        assertThat(jdbc.queryForObject("SELECT ai_started_at FROM chat_turns WHERE id=?",LocalDateTime.class,c.turn().turnId())).isNull();
        var start=v2.beginCall(c,sid);assertThat(start).isNotNull();assertThat(v2.complete(c,decoded(c,sid,"SUCCESS"),start,start.plusNanos(1000000),1)).isTrue();
        var read=reads.read(owner,c.turn().conversationPublicId(),c.turn().clientTurnId());assertThat(read.status()).isEqualTo("COMPLETED");assertThat(read.result().protocol_version()).isEqualTo(2);
        assertThat(read.result().slots().size()).isEqualTo(16);assertThat(read.result().recommendations()).hasSize(1);assertThat(read.result().recommendations().get(0).match_type()).isEqualTo("hard_match");
        assertThat(json.writeValueAsString(read)).doesNotContain("owner_boundary","engine_sha256","provider_usage","api_key");
        receipt.put("stored_v2_turn",c.turn().clientTurnId());
    }
    @Test @Order(3) void rejectedFailedUnknownRemainSeparateAndForceNewContext(){
        for(String outcome:List.of("REJECTED","FAILED","UNKNOWN")){var owner=owner();var c=claim(owner);String sid=UUID.randomUUID().toString();v2.bindSession(c,sid);var start=v2.beginCall(c,sid);
            assertThat(start).isNotNull();
            assertThat(v2.complete(c,decoded(c,sid,outcome),start,start,0)).isTrue();assertThat(reads.read(owner,c.turn().conversationPublicId(),c.turn().clientTurnId()).status()).isEqualTo(outcome);
            assertThat(conversations.read(owner,c.turn().conversationPublicId()).state()).isEqualTo("CONTEXT_LOST");
            assertThat(turns.findExisting(owner,c.turn().conversationPublicId(),c.turn().input()).status()).isEqualTo(outcome);
        }
    }
    @Test @Order(4) void concurrentDuplicateAndOnePendingConversationHaveOneClaim()throws Exception{
        var owner=owner();String conversation=conversations.create(owner).conversation_id();var input=new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC CONCURRENT");
        var pool=Executors.newFixedThreadPool(2);try{var a=pool.submit(()->v2.claim(owner,conversation,input,prepared()));var b=pool.submit(()->v2.claim(owner,conversation,input,prepared()));
            assertThat(List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS)).stream().filter(v->v.claim()!=null).count()).isEqualTo(1);
            assertThatThrownBy(()->v2.claim(owner,conversation,new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC OTHER"),prepared())).isInstanceOf(ChatRequestException.class).hasMessageContaining("đang được xử lý");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns t JOIN conversations c ON c.id=t.conversation_id WHERE c.public_id=?",Long.class,conversation)).isEqualTo(1);
            var old=turns.findExisting(owner,conversation,input);assertThat(old.status()).isEqualTo("PROCESSING");
            conversations.restart(owner,conversation);
        }finally{pool.shutdownNow();}
    }
    @Test @Order(5) void lateResponseRestartRecoveryAndWrongOwnerCannotBindOrComplete(){
        var owner=owner();var c=claim(owner);String sid=UUID.randomUUID().toString();v2.bindSession(c,sid);var start=v2.beginCall(c,sid);var replacement=conversations.restart(owner,c.turn().conversationPublicId());
        assertThat(v2.complete(c,decoded(c,sid,"SUCCESS"),start,start,0)).isFalse();assertThat(v2.bindSession(c,UUID.randomUUID().toString())).isFalse();
        assertThatThrownBy(()->reads.read(owner(),c.turn().conversationPublicId(),c.turn().clientTurnId())).isInstanceOf(ChatRequestException.class);
        assertThat(conversations.read(owner,replacement.conversation_id()).state()).isEqualTo("ACTIVE");
        var crash=claim(owner);String second=UUID.randomUUID().toString();v2.bindSession(crash,second);v2.beginCall(crash,second);
        var expired=new ChatTurnService(jdbc,Clock.fixed(crash.turn().leaseUntil().plusSeconds(1).toInstant(ZoneOffset.UTC),ZoneOffset.UTC));
        tx.executeWithoutResult(s->assertThat(expired.recoverExpired(crash.turn().conversationId())).isTrue());
        assertThat(v2.complete(crash,decoded(crash,second,"SUCCESS"),start,start,0)).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,crash.turn().turnId())).isEqualTo("UNKNOWN");
    }
    @Test @Order(6) void publicationRevisionFenceDoesNotUseAiRevisionAndRollsBackFixture(){
        tx.executeWithoutResult(s->{
            jdbc.update("UPDATE publication_control SET revision=41 WHERE id=1");var owner=owner();var c=claim(owner);assertThat(c.webRevision()).isEqualTo(41);
            assertThat(c.binding().path("publication_revision").asLong()).isEqualTo(search.path("trace").path("publication_revision").asLong());
            jdbc.update("UPDATE publication_control SET revision=42 WHERE id=1");assertThat(v2.bindSession(c,UUID.randomUUID().toString())).isFalse();s.setRollbackOnly();
        });
    }
    @Test @Order(7) void readerRestartKeepsNewHistoryAndNoAppDdlOrOtherBusinessWrites(){
        String turn=(String)receipt.get("stored_v2_turn");assertThat(turn).isNotBlank();
        var newReader=new ChatReadService(new JdbcTemplate(source("app")),conversations,new ObjectMapper());
        var row=jdbc.queryForMap("SELECT c.public_id,c.guest_session_hash FROM conversations c JOIN chat_turns t ON t.conversation_id=c.id WHERE t.client_turn_id=?",turn);
        assertThat(newReader.read(new ChatOwner(null,(String)row.get("guest_session_hash")),(String)row.get("public_id"),turn).result().recommendations()).hasSize(1);
        // Staging deliberately retains earlier native-UI guest carts. Check
        // every existing row/column instead of assuming an empty database.
        assertThat(businessSnapshot()).isEqualTo(businessBefore);
        assertThat(jdbc.queryForList("SHOW GRANTS").toString()).doesNotContain("ALTER","CREATE","DROP");
    }
    @Test @Order(8) void feedbackTargetsOwnedV2TurnAndRemainsIndependentOfVerifierSuitability(){
        String client=(String)receipt.get("stored_v2_turn");var row=jdbc.queryForMap("SELECT c.public_id,c.guest_session_hash,t.id FROM conversations c JOIN chat_turns t ON t.conversation_id=c.id WHERE t.client_turn_id=?",client);
        var owner=new ChatOwner(null,(String)row.get("guest_session_hash"));String conversation=(String)row.get("public_id"),product=search.path("recommended_products").get(0).path("product_id").asString();
        assertThat(reads.read(owner,conversation,client).result().recommendations().get(0).suitable()).isNull();
        var feedback=context.getBean(ProductFeedbackService.class);var first=feedback.save(owner,conversation,client,product,true);var replay=feedback.save(owner,conversation,client,product,true);
        assertThat(replay.updated_at()).isEqualTo(first.updated_at());assertThat(reads.read(owner,conversation,client).result().recommendations().get(0).suitable()).isTrue();
        assertThatThrownBy(()->feedback.save(owner(),conversation,client,product,false)).isInstanceOf(ChatRequestException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",Long.class,row.get("id"))).isEqualTo(1);
    }
    @Test @Order(9) void memberSecurityRevisionAndAdminCannotBypassGuestOwner(){
        tx.executeWithoutResult(s->{
            var now=LocalDateTime.now(ZoneOffset.UTC);String email="aiu05-"+UUID.randomUUID()+"@example.invalid";var account=Account.register(email,email,"SYNTHETIC AIU05 MEMBER","SYNTHETIC_NON_LOGIN_HASH",now);account.verifyEmail(now);
            jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,locked,email_verified_at,must_change_password,security_revision,created_at,updated_at) VALUES(?,?,?,?,?,'MEMBER',FALSE,?,FALSE,?,?,?)",account.getPublicId(),email,email,account.getDisplayName(),account.getPasswordHash(),now,account.getSecurityRevision(),now,now);
            long id=jdbc.queryForObject("SELECT id FROM accounts WHERE public_id=?",Long.class,account.getPublicId());org.springframework.test.util.ReflectionTestUtils.setField(account,"id",id);
            var owner=new ChatOwner(new AccountPrincipal(account),null);var c=claim(owner);assertThat(c.binding().path("security_revision").asLong()).isEqualTo(account.getSecurityRevision());
            String guest=conversations.create(owner()).conversation_id();assertThatThrownBy(()->conversations.read(owner,guest)).isInstanceOf(ChatRequestException.class);
            account.changeAccess(Account.Role.ADMIN,false,now);jdbc.update("UPDATE accounts SET role='ADMIN',security_revision=? WHERE id=?",account.getSecurityRevision(),id);
            assertThatThrownBy(()->conversations.read(new ChatOwner(new AccountPrincipal(account),null),guest)).isInstanceOf(ChatRequestException.class);
            var stats=new thesis.webplatform.statistics.StatisticsService(jdbc).read(new AccountPrincipal(account),new thesis.webplatform.statistics.StatisticsRange(now.toLocalDate().minusDays(1),now.toLocalDate().plusDays(1)));
            assertThat(Long.parseLong(stats.chat().states().get("FAILED"))).isPositive();
            assertThat(Long.parseLong(stats.timing().failed().sample_count())).isGreaterThanOrEqualTo(Long.parseLong(stats.chat().states().get("FAILED")));
            assertThatThrownBy(()->v2.bindSession(c,UUID.randomUUID().toString())).isInstanceOf(ChatRequestException.class).hasMessageContaining("hết hiệu lực");s.setRollbackOnly();
        });
    }
    @Test @Order(10) void aiToDetailToCartUsesCurrentWebPriceAndNeverChatMoney(){
        tx.executeWithoutResult(s->{
            String product=search.path("recommended_products").get(0).path("product_id").asString();var catalog=context.getBean(CatalogReadService.class);var card=catalog.detail(product);
            var cart=context.getBean(CartService.class);String hash=owner().guestHash();cart.createGuest(hash);var owner=new CartOwner(null,hash);
            var operation=new CartInput.Add(UUID.randomUUID().toString(),product,1);var first=cart.add(owner,operation);assertThat(cart.add(owner,operation)).isEqualTo(first);
            assertThat(cart.view(owner).total_vnd()).isEqualTo(card.effective_price_vnd());assertThat(cart.view(owner).items()).hasSize(1);
            assertThatThrownBy(()->CartInput.add(json.createObjectNode().put("operation_key",UUID.randomUUID().toString()).put("product_id",product).put("quantity",1).put("price",1))).isInstanceOf(CartRequestException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders",Long.class)).isZero();s.setRollbackOnly();
        });
    }
    @Test @Order(11) void disabledIdsAreNotPurchasableAndFixedOnlySurvivesStaleFx(){
        tx.executeWithoutResult(s->{
            jdbc.update("UPDATE fx_snapshots SET source_updated_at=UTC_TIMESTAMP(6)-INTERVAL 73 HOUR WHERE id=(SELECT fx_snapshot_id FROM catalog_generations WHERE id=(SELECT active_generation_id FROM publication_control WHERE id=1))");
            var c=claim(owner());assertThat(c.turn().allowedModes()).containsExactly(AiChatClient.PricingMode.FIXED_VND);String sid=UUID.randomUUID().toString();v2.bindSession(c,sid);var start=v2.beginCall(c,sid);
            String product=search.path("recommended_products").get(0).path("product_id").asString();jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",product);
            assertThat(v2.complete(c,decoded(c,sid,"SUCCESS"),start,start,0)).isTrue();
            var read=reads.read(c.owner(),c.turn().conversationPublicId(),c.turn().clientTurnId());assertThat(read.result().actual_count()).isEqualTo(1);assertThat(read.result().valid_count()).isZero();assertThat(read.result().recommendations()).isEmpty();s.setRollbackOnly();
        });
    }
    @Test @Order(12) void crashAfterSuccessSnapshotsRollsBackAllWritesBeforeUnknown(){
        var c=claim(owner());String sid=UUID.randomUUID().toString();v2.bindSession(c,sid);var start=v2.beginCall(c,sid);
        var fault=new JdbcTemplate(jdbc.getDataSource()){@Override public int update(String sql,Object...args){if(sql.startsWith("UPDATE chat_turns SET trace_safe_json="))throw new IllegalStateException("SYNTHETIC_FAILURE_AFTER_SNAPSHOT");return super.update(sql,args);}};
        var failing=new ChatV2TurnService(fault,turns,context.getBean(ChatCompletionService.class),context.getBean(CatalogReadService.class),context.getBean(CatalogProofReader.class),json,Clock.systemUTC());
        assertThatThrownBy(()->tx.execute(s->failing.complete(c,decoded(c,sid,"SUCCESS"),start,start,0))).hasMessage("SYNTHETIC_FAILURE_AFTER_SNAPSHOT");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id=?",Long.class,c.turn().turnId())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,c.turn().turnId())).isEqualTo("PROCESSING");assertThat(turns.markUnknown(c.turn())).isTrue();
    }
    @Test @Order(13) void expiryDuringFinalTraceWriteRollsBackSuccessAndTypedFailure(){
        for(String outcome:List.of("SUCCESS","FAILED")){
            var c=claim(owner());String sid=UUID.randomUUID().toString();v2.bindSession(c,sid);var start=v2.beginCall(c,sid);var ticks=new java.util.concurrent.atomic.AtomicInteger();
            Clock advancing=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return (ticks.getAndIncrement()==0?c.turn().leaseUntil().minusSeconds(1):c.turn().leaseUntil()).toInstant(ZoneOffset.UTC);}};
            var service=new ChatV2TurnService(jdbc,turns,context.getBean(ChatCompletionService.class),context.getBean(CatalogReadService.class),context.getBean(CatalogProofReader.class),json,advancing);
            assertThatThrownBy(()->tx.execute(s->service.complete(c,decoded(c,sid,outcome),start,start,0))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_LEASE_EXPIRED"));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id=?",Long.class,c.turn().turnId())).isZero();assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,c.turn().turnId())).isEqualTo("PROCESSING");assertThat(turns.markUnknown(c.turn())).isTrue();
        }
    }
    AiChatV2Client.Prepared syntheticBgePrepared()throws Exception{
        long generation=jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class);
        var base=json.readTree(jdbc.queryForObject("SELECT proof_json FROM catalog_generations WHERE id=?",String.class,generation));
        if(base.path("proof_schema_version").asString().equals("catalog-proof-v3")){
            var cap=prepared().capability().asObject().put("config_epoch","aiu06-fixture-no-paid");return new AiChatV2Client.Prepared(cap,System.nanoTime()+TimeUnit.SECONDS.toNanos(95));
        }
        String baseHash=CatalogBgeProofVerifier.hash(base);var proof=base.deepCopy().asObject();proof.put("proof_schema_version","catalog-proof-v3").put("base_retrieval_proof_sha256",baseHash);
        JsonNode pins;try(var stream=getClass().getResourceAsStream("/aiu06-reranker-config.json")){pins=json.readTree(stream.readAllBytes());}
        var reranker=pins.deepCopy().asObject();String ref=base.path("retrieval").path("ref").asString().replace("/compact","/reranker");reranker.put("ref",ref).put("full_readback","PASS");
        var probe=reranker.putObject("query").put("outcome","PASS");var ids=new ArrayList<String>();base.path("retrieval").path("query").path("ids").forEach(id->ids.add(id.asString()));Collections.sort(ids);
        var idArray=probe.putArray("ids");var scores=probe.putArray("scores");for(int i=0;i<ids.size();i++){idArray.add(ids.get(i));scores.add(Integer.toString(i));}
        var ordered=probe.putArray("order");for(int i=ids.size()-1;i>=0;i--)ordered.add(ids.get(i));proof.set("reranker",reranker);
        jdbc.update("UPDATE catalog_generations SET proof_json=? WHERE id=?",json.writeValueAsString(proof),generation);
        var cap=prepared().capability().asObject();cap.put("bge","BGE_V2_M3_CPU_FP32").put("engine_version","aiu06-bge-v1").put("config_epoch","aiu06-fixture-no-paid");
        var identity=cap.path("artifact_identity").asObject();identity.put("artifact_ref",ref).put("proof_sha256",CatalogBgeProofVerifier.hash(proof)).put("base_retrieval_proof_sha256",baseHash);identity.set("reranker",pins);
        return new AiChatV2Client.Prepared(cap,System.nanoTime()+TimeUnit.SECONDS.toNanos(95));
    }
    @Test @Order(14) void bgeV3ClaimModeTraceAndHistoryRemainCompatibleInRollbackTransaction(){
        // Both provenance contracts are fixtures; neither calls a provider.
        for(boolean live:List.of(false,true))tx.executeWithoutResult(transaction->{
            try{
                var prepared=syntheticBgePrepared();var owner=owner();String conversation=conversations.create(owner).conversation_id();
                if(live){var cap=prepared.capability().asObject().put("provider_mode","GUARDED_SHARED_LEDGER");prepared=new AiChatV2Client.Prepared(cap,prepared.deadline());}
                var claim=v2.claim(owner,conversation,new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC AIU06 BGE"),prepared).claim();
                assertThat(jdbc.queryForObject("SELECT mode FROM chat_turns WHERE id=?",String.class,claim.turn().turnId())).isEqualTo(live?"STAGING_LIVE_V2_BGE":"SYNTHETIC_V2_BGE");
                String sid=UUID.randomUUID().toString();assertThat(v2.bindSession(claim,sid)).isTrue();var start=v2.beginCall(claim,sid);
                var body=search.deepCopy();body.asObject().put("session_id",sid);var trace=body.path("trace").asObject();
                trace.put("engine_version","aiu06-bge-v1").put("config_epoch","aiu06-fixture-no-paid").put("ranking_mode","hybrid_bge").put("layer",live?"GUARDED_PROVIDER":"SYNTHETIC_PROVIDER_BGE");trace.set("artifact_identity",prepared.capability().path("artifact_identity"));body.asObject().putArray("warnings");
                var decoded=AiChatV2Codec.decode(json.writeValueAsBytes(body),200,new AiChatV2Codec.Expected(sid,"aiu06-bge-v1",trace.path("engine_sha256").asString(),"aiu06-fixture-no-paid",trace.path("catalog_version").asString(),trace.path("fx_snapshot_id").asString(),trace.path("publication_revision").asLong(),trace.path("artifact_identity"),claim.turn().allowedModes()));
                assertThat(v2.complete(claim,decoded,start,start,0)).isTrue();var read=reads.read(owner,conversation,claim.turn().clientTurnId());
                assertThat(read.status()).isEqualTo("COMPLETED");assertThat(read.result().protocol_version()).isEqualTo(2);assertThat(read.result().recommendations()).hasSize(1);
                assertThat(json.writeValueAsString(read)).doesNotContain("provider_usage","owner_boundary","reranker");
                transaction.setRollbackOnly();
            }catch(Exception failure){throw new IllegalStateException("SYNTHETIC_BGE_DATABASE_CHECK_FAILED",failure);}
        });
    }
    @Test @Order(15) void bgeProofHashMismatchRefusesClaimBeforeBootstrap(){
        tx.executeWithoutResult(transaction->{
            try{
                var prepared=syntheticBgePrepared();var cap=prepared.capability();cap.path("artifact_identity").asObject().put("proof_sha256","f".repeat(64));
                var bad=new AiChatV2Client.Prepared(cap,prepared.deadline());var owner=owner();String conversation=conversations.create(owner).conversation_id();
                assertThatThrownBy(()->v2.claim(owner,conversation,new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC AIU06 TAMPER"),bad)).isInstanceOf(ChatRequestException.class);
                transaction.setRollbackOnly();
            }catch(Exception failure){throw new IllegalStateException("SYNTHETIC_BGE_TAMPER_CHECK_FAILED",failure);}
        });
    }
    @AfterAll void receipt()throws Exception{
        if(context!=null){
            int recovered=0;for(long id:jdbc.queryForList("SELECT DISTINCT conversation_id FROM chat_turns WHERE input_message IN ('SYNTHETIC AIU05 REQUEST','SYNTHETIC CONCURRENT') AND status='PROCESSING' AND lease_until<=UTC_TIMESTAMP(6)",Long.class))if(turns.recoverExpired(id))recovered++;
            receipt.put("expired_own_synthetic_fixtures_recovered",recovered);receipt.put("layer","REAL_MYSQL_STAGING_SYNTHETIC_CHAT");receipt.put("paid_http",0);receipt.put("retention","Synthetic history retained; no delete/reset");
            receipt.put("status_counts",jdbc.queryForList("SELECT status,COUNT(*) count FROM chat_turns GROUP BY status"));
            String path=System.getProperty("aiu05.receipt");if(path!=null)Files.writeString(Path.of(path),json.writeValueAsString(receipt),StandardOpenOption.CREATE_NEW);context.close();}
    }
}
