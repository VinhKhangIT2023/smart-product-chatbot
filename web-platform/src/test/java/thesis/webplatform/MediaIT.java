package thesis.webplatform;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.*;
import thesis.webplatform.media.*;
import static thesis.webplatform.catalog.CatalogSourceReaderTest.*;
import static thesis.webplatform.media.SafeImageDecoderTest.image;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="thesis.media.enabled=true",webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class MediaIT {
    static final Path ROOT=temporaryRoot();
    static Path temporaryRoot(){try{return Files.createTempDirectory("thesis-w11-it-").toRealPath();}catch(IOException e){throw new IllegalStateException("Cannot create own test storage");}}
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry){registry.add("thesis.media.root",ROOT::toString);}
    @Autowired MediaService media;
    @Autowired MediaMetadataService metadata;
    @Autowired MediaStorage storage;
    @Autowired SafeImageDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService accountService;
    @Autowired AccountRepository accounts;
    @Autowired CatalogSourceReader reader;
    @Autowired CatalogImportService importer;
    @Autowired CatalogReadService catalog;
    @Autowired thesis.webplatform.catalog.admin.CatalogAdminCategoryService categories;
    @Autowired thesis.webplatform.catalog.admin.CatalogAdminProductService productWrites;
    @Autowired thesis.webplatform.catalog.admin.CatalogAdminReadService adminCatalog;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port;
    final List<Long> fixtureAccounts=new ArrayList<>();
    Account admin,member,forced;
    @BeforeEach void identities(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM media_assets",Long.class)).isZero();
        admin=identity("ADMIN",false);member=identity("MEMBER",false);forced=identity("ADMIN",true);
    }
    private Account identity(String role,boolean force){String email="w11-"+UUID.randomUUID()+"@example.invalid";accountService.register(email,"Synthetic image operator","Synthetic-media-password","Synthetic-media-password");var a=accounts.findByEmailLogin(email).orElseThrow();fixtureAccounts.add(a.getId());jdbc.update("UPDATE accounts SET role=?,email_verified_at=UTC_TIMESTAMP(6),must_change_password=? WHERE id=?",role,force,a.getId());jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",a.getId());return accounts.findById(a.getId()).orElseThrow();}
    private AccountPrincipal principal(Account a){return new AccountPrincipal(accounts.findById(a.getId()).orElseThrow());}
    private MockMultipartFile file() throws Exception{return new MockMultipartFile("file","../../untrusted-original.png","image/png",image("png"));}
    private long count(){return jdbc.queryForObject("SELECT COUNT(*) FROM media_assets",Long.class);}
    @AfterEach void removeOwnDatabaseFixtures(){
        for(long actor:fixtureAccounts){
            var generations=jdbc.queryForList("SELECT g.id FROM catalog_generations g WHERE EXISTS(SELECT 1 FROM generation_products gp JOIN products p ON p.id=gp.product_id WHERE gp.generation_id=g.id AND p.created_by=?) OR EXISTS(SELECT 1 FROM generation_categories gc JOIN categories c ON c.id=gc.category_id WHERE gc.generation_id=g.id AND c.created_by=?) ORDER BY g.id DESC",Long.class,actor,actor);
            for(long g:generations){jdbc.update("DELETE FROM catalog_sync_jobs WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_products WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_categories WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_generations WHERE id=?",g);}
            jdbc.update("DELETE FROM catalog_admin_audit WHERE actor_id=?",actor);jdbc.update("DELETE FROM client_operations WHERE owner_scope=?","ADMIN:"+actor);
            for(long p:jdbc.queryForList("SELECT id FROM products WHERE created_by=?",Long.class,actor)){jdbc.update("UPDATE products SET desired_revision_id=NULL WHERE id=?",p);jdbc.update("DELETE FROM product_media WHERE revision_id IN(SELECT id FROM product_revisions WHERE product_id=?)",p);jdbc.update("DELETE FROM product_revisions WHERE product_id=?",p);jdbc.update("DELETE FROM inventory WHERE product_id=?",p);jdbc.update("DELETE FROM products WHERE id=?",p);}
            for(long c:jdbc.queryForList("SELECT id FROM categories WHERE created_by=? ORDER BY id DESC",Long.class,actor))jdbc.update("DELETE FROM categories WHERE id=?",c);
            jdbc.update("DELETE FROM media_assets WHERE uploaded_by=?",actor);jdbc.update("DELETE FROM account_tokens WHERE account_id=?",actor);jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",actor);jdbc.update("DELETE FROM accounts WHERE id=?",actor);
        }fixtureAccounts.clear();
    }
    @AfterAll static void removeOwnTemporaryRoot() throws Exception {
        Path absolute=ROOT.toAbsolutePath().normalize();assertThat(absolute.getFileName().toString()).startsWith("thesis-w11-it-");assertThat(absolute.toRealPath()).isEqualTo(absolute);
        try(var paths=Files.walk(absolute)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList()){assertThat(path.toAbsolutePath().normalize().startsWith(absolute)).isTrue();Files.delete(path);}}
    }
    @Test void adminUploadPreviewAndVietnameseFormAreProtectedAndPendingIsNotPublic() throws Exception {
        var actor=principal(admin);mvc.perform(get("/admin/media").with(user(actor))).andExpect(status().isOk()).andExpect(content().string(containsString("Ảnh sản phẩm"))).andExpect(content().string(containsString("_csrf"))).andExpect(content().string(containsString("accept=\"image/jpeg,image/png\"")));
        var result=mvc.perform(multipart("/api/admin/media").file(file()).with(user(actor)).with(csrf())).andExpect(status().isCreated()).andExpect(jsonPath("$.data.content_type").value("image/png")).andExpect(jsonPath("$.data.storage_key").doesNotExist()).andReturn();
        String id=json.readTree(result.getResponse().getContentAsString()).path("data").path("asset_id").asString();assertThat(id).matches("[0-9a-f-]{36}");assertThat(count()).isEqualTo(1);var row=jdbc.queryForMap("SELECT storage_key,state FROM media_assets WHERE public_id=?",id);assertThat(row.get("storage_key")).isEqualTo(id+".png");assertThat(row.get("state")).isEqualTo("STAGED");
        mvc.perform(get("/api/admin/media/"+id).with(user(actor))).andExpect(status().isOk()).andExpect(content().contentType("image/png")).andExpect(header().string("Cache-Control",containsString("no-store"))).andExpect(header().string("X-Content-Type-Options","nosniff"));
        mvc.perform(get("/media/"+id)).andExpect(status().isNotFound());mvc.perform(get("/api/admin/media/"+id)).andExpect(status().isUnauthorized());mvc.perform(get("/api/admin/media/"+id).with(user(principal(member)))).andExpect(status().isForbidden());
        assertThat(Files.exists(ROOT.resolve("objects").resolve(id+".png"))).isTrue();assertThat(Files.exists(ROOT.resolve("staging").resolve(id+".png"))).isTrue();
    }
    @Test void attachingValidatedUploadKeepsPrivateRevisionAndTamperedNewRequestCannotPersist() throws Exception {
        var actor=principal(admin);var uploaded=media.upload(actor,file());String key=UUID.randomUUID().toString();var category=categories.create(actor,new thesis.webplatform.catalog.admin.CatalogAdminCategoryService.Input(UUID.randomUUID().toString(),"Synthetic media category",null),UUID.randomUUID().toString());
        var body=json.createObjectNode().put("operation_key",key).put("title","Synthetic attached image").put("category_id",category.category_id()).put("pricing_mode","FIXED_VND").put("fixed_price_vnd","25000").put("initial_stock",2);body.putArray("media").addObject().put("asset_id",uploaded.asset_id()).put("position",0);
        var created=productWrites.create(actor,body,UUID.randomUUID().toString());assertThat(adminCatalog.detail(actor,created.product_id()).media()).hasSize(1);assertThat(adminCatalog.detail(actor,created.product_id()).media().get(0).state()).isEqualTo("STAGED");
        mvc.perform(get("/api/admin/media").with(user(actor))).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].asset_id").value(uploaded.asset_id())).andExpect(jsonPath("$.data.items[0].storage_key").doesNotExist()).andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(get("/api/admin/media")).andExpect(status().isUnauthorized());mvc.perform(get("/api/admin/media?size=101").with(user(actor))).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/admin/products/"+created.product_id()+"/edit").with(user(actor))).andExpect(status().isOk()).andExpect(content().string(containsString(uploaded.asset_id())));mvc.perform(get("/media/"+uploaded.asset_id())).andExpect(status().isNotFound());
        mvc.perform(get("/admin/products").param("keyword",created.product_id()).with(user(actor))).andExpect(status().isOk()).andExpect(content().string(containsString("src=\"/api/admin/media/"+uploaded.asset_id()+"\""))).andExpect(content().string(containsString("Mã sản phẩm: "+created.product_id()))).andExpect(content().string(not(containsString("src=\"/media/"+uploaded.asset_id()+"\""))));
        mvc.perform(get("/api/admin/media/"+uploaded.asset_id()).with(user(actor))).andExpect(status().isOk());mvc.perform(get("/api/admin/media/"+uploaded.asset_id())).andExpect(status().isUnauthorized());
        var clear=json.createObjectNode().put("expected_revision",1);clear.putArray("media");assertThat(productWrites.edit(actor,created.product_id(),clear,UUID.randomUUID().toString()).revision()).isEqualTo("2");assertThat(adminCatalog.detail(actor,created.product_id()).media()).isEmpty();
        mvc.perform(get("/admin/products").param("keyword",created.product_id()).with(user(actor))).andExpect(status().isOk()).andExpect(content().string(not(containsString("src=\"/api/admin/media/"+uploaded.asset_id()+"\""))));
        Path object=ROOT.resolve("objects").resolve(uploaded.asset_id()+".png");Files.write(object,new byte[]{1,2,3});assertThat(productWrites.create(actor,body,UUID.randomUUID().toString())).isEqualTo(created);
        long products=jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class);var changed=body.deepCopy().put("operation_key",UUID.randomUUID().toString());assertThatThrownBy(()->productWrites.create(actor,changed,UUID.randomUUID().toString())).isInstanceOf(MediaException.class);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isEqualTo(products);
        mvc.perform(get("/api/admin/media/"+uploaded.asset_id()).with(user(actor))).andExpect(status().isServiceUnavailable());
    }
    @Test void permissionCsrfForcedPasswordAndMultipleFileRequestsDoNotPersist() throws Exception {
        mvc.perform(multipart("/api/admin/media").file(file())).andExpect(status().isForbidden());mvc.perform(multipart("/api/admin/media").file(file()).with(csrf())).andExpect(status().isUnauthorized());mvc.perform(multipart("/api/admin/media").file(file()).with(user(principal(member))).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(multipart("/api/admin/media").file(file()).servletPath("/api/admin/media").with(user(principal(forced))).with(csrf())).andExpect(status().isForbidden());mvc.perform(multipart("/api/admin/media").file(file()).file(file()).with(user(principal(admin))).with(csrf())).andExpect(status().isUnprocessableEntity());
        assertThat(count()).isZero();
    }
    @Test void invalidOversizedAndCorruptFileReturnSafeErrorsWithoutPathOrFilename() throws Exception {
        var actor=principal(admin);for(var input:List.of(new MockMultipartFile("file","secret-source-path.html","image/png","<html>fake</html>".getBytes()),new MockMultipartFile("file","secret.png","image/jpeg",image("png"))))mvc.perform(multipart("/api/admin/media").file(input).with(user(actor)).with(csrf())).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("MEDIA_INVALID_IMAGE")).andExpect(content().string(not(containsString("secret-source-path"))));
        mvc.perform(multipart("/api/admin/media").file(new MockMultipartFile("file","large.png","image/png",new byte[SafeImageDecoder.MAX_BYTES+1])).with(user(actor)).with(csrf())).andExpect(status().is(413));assertThat(count()).isZero();
    }
    @Test void staleActorAtMetadataCommitLeavesOnlyPrivateOrphan() throws Exception {
        var actor=principal(admin);byte[] bytes=image("png");long beforeFiles;try(var files=Files.list(ROOT.resolve("objects"))){beforeFiles=files.count();}
        var file=new MockMultipartFile("file","image.png","image/png",bytes){@Override public InputStream getInputStream(){jdbc.update("UPDATE accounts SET role='MEMBER',security_revision=security_revision+1 WHERE id=?",admin.getId());return new ByteArrayInputStream(bytes);}};
        assertThatThrownBy(()->media.upload(actor,file)).hasMessage("SESSION_EXPIRED");assertThat(count()).isZero();try(var files=Files.list(ROOT.resolve("objects"))){assertThat(files.count()).isEqualTo(beforeFiles+1);} // No cleaner deletes the already stored orphan.
    }
    @Test void outerDatabaseRollbackDoesNotPublishOrDeleteCleanFile() throws Exception {
        var clean=decoder.clean(new ByteArrayInputStream(image("png")),"image/png");String id=UUID.randomUUID().toString();var stored=storage.store(id,clean);
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->{metadata.save(principal(admin),stored);throw new IllegalStateException("fixture outer rollback");})).hasMessage("fixture outer rollback");assertThat(count()).isZero();assertThat(Files.exists(ROOT.resolve("objects").resolve(stored.key()))).isTrue();mvc.perform(get("/media/"+id)).andExpect(status().isNotFound());
    }
    @Test void publicRequiresCurrentPublishedRevisionAvailableStateAndDisableOverlay() throws Exception {
        var actor=principal(admin);var uploaded=media.upload(actor,file());String asset=uploaded.asset_id();jdbc.update("UPDATE media_assets SET state='AVAILABLE' WHERE public_id=?",asset);mvc.perform(get("/media/"+asset)).andExpect(status().isNotFound());
        new TransactionTemplate(transactions).execute(status->{
            try{
                var row=row("W11_"+UUID.randomUUID().toString().replace("-",""));Path source=ROOT.resolve(UUID.randomUUID()+".csv");Files.writeString(source,csv(List.of(row),CatalogSourceReader.HEADERS));var receipt=importer.importSnapshot(reader.read(source,CatalogSourceReader.sha256(Files.readAllBytes(source))),10);long g=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,receipt.generationId());long revision=jdbc.queryForObject("SELECT revision_id FROM generation_products WHERE generation_id=?",Long.class,g);
                jdbc.update("INSERT INTO product_media(revision_id,asset_id,position) VALUES(?,(SELECT id FROM media_assets WHERE public_id=?),0)",revision,asset);jdbc.update("UPDATE categories SET state='ACTIVE'");jdbc.update("UPDATE catalog_generations SET state='ACTIVE',manifest_hash=?,proof_json=JSON_OBJECT('fixture','STUB') WHERE id=?","a".repeat(64),g);jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,revision=revision+1 WHERE id=1",g);
                assertThat(catalog.detail(row.get("product_id")).image_url()).isEqualTo("/media/"+asset);
                mvc.perform(get("/media/"+asset)).andExpect(status().isOk()).andExpect(content().contentType("image/png"));jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=(SELECT product_id FROM generation_products WHERE generation_id=?)",g);mvc.perform(get("/media/"+asset)).andExpect(status().isNotFound());
                jdbc.update("UPDATE products SET immediate_disabled=FALSE WHERE id=(SELECT product_id FROM generation_products WHERE generation_id=?)",g);jdbc.update("UPDATE media_assets SET state='STAGED' WHERE public_id=?",asset);mvc.perform(get("/media/"+asset)).andExpect(status().isNotFound());assertThat(catalog.detail(row.get("product_id")).image_url()).isNull();status.setRollbackOnly();return null;
            }catch(Exception e){throw new IllegalStateException("W11 synthetic reference test failed",e);}
        });assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("BOOTSTRAP");
    }
    @Test void tamperedOrMissingObjectFailsClosedEvenForAdmin() throws Exception {
        var actor=principal(admin);var upload=media.upload(actor,file());String id=upload.asset_id();Path objects=ROOT.resolve("objects").toAbsolutePath().normalize(),held=ROOT.resolve("objects-held").toAbsolutePath().normalize();assertThat(objects.toRealPath()).isEqualTo(objects);assertThat(objects.startsWith(ROOT)&&held.startsWith(ROOT)).isTrue();
        Files.move(objects,held);try{assertThatThrownBy(()->media.upload(actor,file())).hasMessage("MEDIA_STORAGE_UNAVAILABLE");assertThat(count()).isEqualTo(1);mvc.perform(get("/api/admin/media/"+id).with(user(actor))).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("MEDIA_STORAGE_UNAVAILABLE"));}finally{Files.move(held,objects);}
        Files.write(ROOT.resolve("objects").resolve(id+".png"),new byte[]{1,2,3});mvc.perform(get("/api/admin/media/"+id).with(user(actor))).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("MEDIA_INTEGRITY_FAILED"));
        mvc.perform(get("/api/admin/media/not-a-uuid").with(user(actor))).andExpect(status().isNotFound());
    }
    @Test void nativeHttpMultipartHeaderCsrfPreviewAndFileLimitWorkThroughTomcat() throws Exception {
        var client=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(5)).build();String base="http://127.0.0.1:"+port;
        var page=client.send(HttpRequest.newBuilder(URI.create(base+"/auth/login")).GET().build(),HttpResponse.BodyHandlers.ofString());assertThat(page.statusCode()).isEqualTo(200);
        var fields=Map.of("email",admin.getEmailLogin(),"password","Synthetic-media-password","_csrf",csrfValue(page.body()));String body=fields.entrySet().stream().map(e->URLEncoder.encode(e.getKey(),StandardCharsets.UTF_8)+"="+URLEncoder.encode(e.getValue(),StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));
        assertThat(client.send(HttpRequest.newBuilder(URI.create(base+"/auth/login")).header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(302);
        var form=client.send(HttpRequest.newBuilder(URI.create(base+"/admin/media")).GET().build(),HttpResponse.BodyHandlers.ofString());assertThat(form.statusCode()).isEqualTo(200);String csrf=csrfValue(form.body());
        var uploaded=client.send(multipartRequest(base,csrf,image("png")),HttpResponse.BodyHandlers.ofString());assertThat(uploaded.statusCode()).isEqualTo(201);String id=json.readTree(uploaded.body()).path("data").path("asset_id").asString();
        var preview=client.send(HttpRequest.newBuilder(URI.create(base+"/api/admin/media/"+id)).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertThat(preview.statusCode()).isEqualTo(200);assertThat(preview.headers().firstValue("Content-Type")).contains("image/png");assertThat(preview.headers().firstValue("Cache-Control").orElse("")).contains("no-store");assertThat(preview.body().length).isGreaterThan(0);
        assertThat(client.send(HttpRequest.newBuilder(URI.create(base+"/media/"+id)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
        var large=client.send(multipartRequest(base,csrf,new byte[SafeImageDecoder.MAX_BYTES+1]),HttpResponse.BodyHandlers.ofString());assertThat(large.statusCode()).isEqualTo(413);assertThat(json.readTree(large.body()).path("error").path("code").asString()).isEqualTo("MEDIA_TOO_LARGE");assertThat(count()).isEqualTo(1);
    }
    private static String csrfValue(String html){var matcher=java.util.regex.Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);assertThat(matcher.find()).isTrue();return matcher.group(1);}
    private static HttpRequest multipartRequest(String base,String csrf,byte[] image) throws Exception {
        String boundary="ThesisFixture"+UUID.randomUUID().toString().replace("-","");var body=new ByteArrayOutputStream();body.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fixture.png\"\r\nContent-Type: image/png\r\n\r\n").getBytes(StandardCharsets.US_ASCII));body.write(image);body.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.US_ASCII));return HttpRequest.newBuilder(URI.create(base+"/api/admin/media")).timeout(Duration.ofSeconds(15)).header("Content-Type","multipart/form-data; boundary="+boundary).header("X-CSRF-TOKEN",csrf).POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
    }
}
